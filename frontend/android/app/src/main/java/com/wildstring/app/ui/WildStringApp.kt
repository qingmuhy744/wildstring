@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringColors
import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildMenuItem
import com.wildstring.app.ui.designsystem.rememberDelayedLoading
import com.wildstring.app.ui.designsystem.SpinnerSize
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.ui.designsystem.WildProgressBar
import com.wildstring.app.diagnostics.DiagnosticLog
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.WildStringMotion
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.activity.compose.LocalActivity
import androidx.core.graphics.drawable.toDrawable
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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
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
import com.wildstring.app.BuildConfig
import com.wildstring.app.R
import com.wildstring.app.playback.MUSIC_QUEUE_LIMIT
import com.wildstring.app.update.AppUpdater
import com.wildstring.app.update.UpdatePrompt
import com.wildstring.app.update.UpdateSettings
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
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.BrowseShell
import com.wildstring.app.ui.designsystem.ProfileFootprintCard
import com.wildstring.app.ui.designsystem.SectionHeader

private val Accent: Color @Composable get() = MaterialTheme.colorScheme.primary
private val Background: Color @Composable get() = MaterialTheme.colorScheme.background
private val Muted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant

internal fun committedPlayerSwipe(distanceDp: Float, speedDp: Float, thresholdDp: Float): Boolean =
    distanceDp >= thresholdDp || (distanceDp >= 16f && speedDp >= PlayerFlingVelocity.value)

/** Lock one axis after touch slop. Count the whole stroke, including the start of a short flick. */
internal fun Modifier.trackSwipeGestures(
    enabled: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onDragOffset: (Float, Boolean) -> Unit,
    onExpand: (() -> Unit)? = null,
): Modifier = if (!enabled && onExpand == null) this else pointerInput(enabled, onDragOffset, onExpand) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val velocity = VelocityTracker().apply { addPointerInputChange(down) }
        var horizontal: Boolean? = null
        while (true) {
            val change = awaitPointerEvent().changes.singleOrNull() ?: break
            if (change.id != down.id || change.isConsumed) break
            val travel = change.position - down.position
            velocity.addPointerInputChange(change)
            if (horizontal == null) {
                if (!change.pressed) break
                if (travel.getDistance() < viewConfiguration.touchSlop) continue
                horizontal = abs(travel.x) > abs(travel.y)
                if ((horizontal && !enabled) || (!horizontal && onExpand == null)) return@awaitEachGesture
            }
            change.consume()
            if (change.pressed) {
                if (horizontal) onDragOffset(travel.x, true)
                continue
            }
            val speed = velocity.calculateVelocity()
            if (horizontal) {
                val forwardSpeed = if (travel.x < 0) -speed.x else speed.x
                val commit = committedPlayerSwipe(abs(travel.x) / density, forwardSpeed / density, 72f)
                onDragOffset(if (commit) travel.x else 0f, false)
                if (commit) {
                    if (travel.x < 0) onNext() else onPrevious()
                }
            } else if (committedPlayerSwipe(-travel.y / density, -speed.y / density, 52f)) {
                onExpand?.invoke()
            }
            return@awaitEachGesture
        }
        if (horizontal == true) onDragOffset(0f, false)
    }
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
fun WildStringApp(model: MusicViewModel, updater: AppUpdater = AppUpdater.get(LocalContext.current)) {
    val state by model.state.collectAsStateWithLifecycle()
    var servers by rememberSaveable { mutableStateOf(false) }
    val preferences by model.settings.state.collectAsStateWithLifecycle()
    val recording by DiagnosticLog.enabled.collectAsStateWithLifecycle()
    if (recording) {
        LaunchedEffect(state.connected, state.tab, state.readingBook) {
            val page = when {
                !state.connected -> "connection"
                state.readingBook -> "reader"
                state.tab in setOf("search", "library", "podcast", "books", "assistant", "profile") -> state.tab
                else -> "other"
            }
            DiagnosticLog.record("page", page)
        }
    }
    val systemDark = isSystemInDarkTheme()
    val dark = when (preferences.appearance) { "light" -> false; "dark" -> true; else -> systemDark }
    val window = LocalActivity.current?.window
    val reading = state.tab == "books" && state.readingBook
    LaunchedEffect(window, dark, reading) {
        window?.setBackgroundDrawable((if (dark) darkColors else lightColors).background.toArgb().toDrawable())
        if (!reading) window?.applySystemBarAppearance(dark)
    }
    val systemMotion = playbackMotionAllowed()
    val motion = systemMotion && preferences.interfaceAnimations
    CompositionLocalProvider(LocalDarkAppearance provides dark,
        LocalSystemMotion provides systemMotion,
        LocalCovers provides rememberCoverState(model),
        LocalAndroidLayoutMode provides currentAndroidLayoutMode(),
        LocalSongListSize provides preferences.songListSize,
        LocalWaveformMotion provides motion,
        LocalTactileFeedback provides rememberTactileFeedback { model.settings.state.value.haptics }) {
        MaterialTheme(
            colorScheme = if (dark) darkColors else lightColors,
            shapes = appShapes,
            motionScheme = if (motion) WildStringMotion.standard else WildStringMotion.reduced,
        ) {
            Surface(Modifier.fillMaxSize().testTag(if (dark) "appearance-dark" else "appearance-light"), color = MaterialTheme.colorScheme.background) {
                if (!state.connected && state.restore != SessionRestore.Idle) {
                    RestoringSession(state, model::retrySession, model::showSignIn) { servers = true }
                } else key(state.serverSelection) {
                    Crossfade(state.connected, animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(), label = "connection") { connected ->
                        if (!motion && connected != state.connected) return@Crossfade
                        if (!connected) {
                            val routes by model.repository.session.routes.collectAsStateWithLifecycle()
                            ConnectionScreen(state, model::connect, updater, routes = routes, onEdit = model::clearConnectionError,
                                connectQr = model::connectQr, cancelQr = model::cancelQr) { servers = true }
                        } else {
                            val indication = ListFeedback(MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.primary)
                            CompositionLocalProvider(androidx.compose.foundation.LocalIndication provides indication) {
                                ProvideAssistantModels(model) { LibraryApp(model, state, updater) }
                            }
                        }
                    }
                }
                if (state.connected) UpdatePrompt(updater)
                LaunchedEffect(state.playing, state.handoff?.pauseEvent()) {
                    if (state.playing && state.current != null && state.handoff != null) model.dismissHandoff()
                }
                if (servers) ServersScreen(model) { servers = false }
            }
        }
    }
}

// Only scrolling content extends behind the dock. Fixed controls reserve the same measured inset.
internal val LocalCatalogBottomPadding = compositionLocalOf { 0.dp }

@Composable
private fun PlaybackHandoffNotice(model: MusicViewModel, saved: SharedPlayback) {
    val action = remember(saved.pauseEvent()) { FeatureAction() }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxSize().testTag("playback-handoff-notice").padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Devices, null, Modifier.size(20.dp), tint = colors.primary)
        val longForm = saved.longForm
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            if (longForm == null) {
                Text(
                    stringResource(R.string.handoff_available, saved.index + 1, saved.trackIds.size, formatTime(saved.positionMs).padStart(5, '0')),
                    style = WildStringType.numeric(MaterialTheme.typography.labelLarge),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            } else {
                val positionLabel = stringResource(R.string.handoff_long_position, formatTime(longForm.positionMs))
                Text(longForm.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(longForm.subtitle, Modifier.weight(1f, fill = false).padding(end = 6.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(formatTime(longForm.positionMs), style = WildStringType.numeric(MaterialTheme.typography.bodySmall),
                        modifier = Modifier.clearAndSetSemantics { contentDescription = positionLabel })
                }
            }
        }
        FilledTonalButton(
            onClick = { scope.launch { action.run { model.acceptHandoff() } } },
            enabled = !action.busy,
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = colors.primaryContainer, contentColor = colors.onPrimaryContainer,
            ),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
        ) {
            if (action.busy) WildSpinner(SpinnerSize.Md20)
            else Text(stringResource(R.string.load), style = MaterialTheme.typography.labelLarge)
        }
        IconButton(onClick = model::dismissHandoff, enabled = !action.busy,
            modifier = Modifier.testTag("handoff-dismiss")) {
            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close),
                modifier = Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
    }
    if (!action.busy && action.message != null && action.message != DONE_STATUS) {
        AlertDialog(
            onDismissRequest = { action.message = null },
            text = { Column { ActionStatus(action) } },
            confirmButton = { TextButton({ action.message = null }) { Text(stringResource(R.string.close)) } },
        )
    }
}

@Composable
private fun PlaybackDock(
    vm: MusicViewModel,
    offer: SharedPlayback?,
    hasPlayer: Boolean,
    modifier: Modifier,
    navigation: (@Composable () -> Unit)? = null,
    overContent: Boolean = true,
    player: @Composable () -> Unit,
) {
    val dark = LocalDarkAppearance.current
    val paper = MaterialTheme.colorScheme.background
    val showSlot = hasPlayer || offer != null
    Column(
        modifier.fillMaxWidth().drawWithCache {
            // The player glass needs a solid backing. Fade only in the space above the dock.
            val feather = WildStringSpacing.page.toPx()
            val fade = Brush.verticalGradient(
                listOf(paper.copy(alpha = 0f), paper), startY = -feather, endY = 0f,
            )
            onDrawBehind {
                if (showSlot || navigation != null) {
                    drawRect(paper)
                    if (overContent) drawRect(fade, Offset(0f, -feather), size.copy(height = feather))
                }
            }
        }.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (showSlot) {
            Surface(
                Modifier.padding(horizontal = 10.dp).widthIn(max = 1060.dp).fillMaxWidth()
                    .height(WildStringSizes.miniPlayer).testTag("playback-slot"),
                shape = WildStringShapes.pill,
                color = WildStringColors.playerGlass(dark),
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(WildStringSizes.hairline, WildStringColors.playerRim(dark)),
                shadowElevation = 2.dp,
            ) {
                Crossfade(offer, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(), label = "handoff") { saved ->
                    if (saved == null) player() else PlaybackHandoffNotice(vm, saved)
                }
            }
            Spacer(Modifier.height(if (navigation != null) 2.dp else 8.dp))
        }
        navigation?.invoke()
    }
}

@Composable
private fun RestoringSession(state: MusicState, retry: () -> Unit, login: () -> Unit, servers: () -> Unit) {
    val waiting = state.restore == SessionRestore.Checking
    Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("session-restore"), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 360.dp).verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (waiting) {
                WildSpinner(SpinnerSize.Lg28)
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
    updater: AppUpdater,
    routes: List<ServerRoute> = emptyList(),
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
    val context = LocalContext.current
    var crashReports by rememberSaveable { mutableStateOf(false) }
    var hasCrashReports by remember { mutableStateOf(com.wildstring.app.diagnostics.CrashHandler.listReports(context).isNotEmpty()) }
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
                if (hasCrashReports) {
                    TextButton({ crashReports = true }, Modifier.heightIn(min = 48.dp).testTag("connection-crash-reports")) {
                        Icon(Icons.Default.BugReport, null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.settings_crash_reports))
                    }
                }
            }
            Surface(Modifier.fillMaxWidth().testTag("connection-routes"), color = MaterialTheme.colorScheme.surface,
                shape = WildStringShapes.panel) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (routes.size > 1) {
                        Text(stringResource(R.string.ws_app_choose_saved_route), style = MaterialTheme.typography.bodySmall)
                        routes.forEach { route -> OutlinedButton({ server = route.url; missingAddress = false; localHttp = route.allowHttp; password = ""; onEdit() }, enabled = !state.connecting) { Text(route.name + " · " + route.url) } }
                    }
                    OutlinedTextField(server, { server = it; missingAddress = false; localHttp = false; onEdit() },
                        Modifier.fillMaxWidth().focusRequester(serverFocus).bringIntoViewRequester(serverBounds), isError = missingAddress,
                        supportingText = if (missingAddress) { { Text(stringResource(R.string.qr_server_required)) } } else null,
                        label = { Text(stringResource(R.string.server_address)) }, placeholder = { Text("music.your-domain.com") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = !state.connecting)
                    Row(Modifier.fillMaxWidth().clickable(enabled = !state.connecting) { localHttp = !localHttp }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(localHttp, { localHttp = it }, enabled = !state.connecting)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.server_allow_http), fontSize = 13.sp)
                    }
                }
            }
            val supportsQr = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
            Surface(Modifier.fillMaxWidth().testTag("connection-account"), color = MaterialTheme.colorScheme.surface,
                shape = WildStringShapes.panel) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(username, { username = it; onEdit() }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.account)) }, singleLine = true, enabled = !state.connecting)
                    OutlinedTextField(password, { password = it; onEdit() }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.password)) }, visualTransformation = PasswordVisualTransformation(), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), enabled = !state.connecting)
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Button(onClick = { submit(false) }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !state.connecting && server.isNotBlank() && username.isNotBlank()) {
                        if (state.connecting) WildSpinner(SpinnerSize.Md20, color = LocalContentColor.current)
                        else Text(stringResource(R.string.connect_sign_in))
                    }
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
        if (updates) UpdateSettingsDialog(dismiss = { updates = false }) { UpdateSettings(updater) }
        else if (crashReports) {
            CrashReportsDialog {
                crashReports = false
                hasCrashReports = com.wildstring.app.diagnostics.CrashHandler.listReports(context).isNotEmpty()
            }
        }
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
private fun LibraryApp(vm: MusicViewModel, state: MusicState, updater: AppUpdater) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val preferences by vm.settings.state.collectAsStateWithLifecycle()
    val libraryLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val selectedPodcastId = (vm.navigation.page as? LibraryPage.Podcasts)?.selectedId
    LaunchedEffect(libraryLifecycle, state.serverSelection) {
        libraryLifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            // Ask mode needs a dialog; leaving the foreground releases any blocked preparation.
            vm.podcastProgress.setPromptHosted(true)
            try {
                vm.refreshLibraries()
                vm.podcastProgress.refreshMode()
                while (true) { kotlinx.coroutines.delay(30_000); vm.refreshLibraries() }
            } finally {
                vm.podcastProgress.setPromptHosted(false)
            }
        }
    }
    LaunchedEffect(libraryLifecycle, state.serverSelection, selectedPodcastId) {
        if (selectedPodcastId == null) return@LaunchedEffect
        libraryLifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            vm.podcastBrowser.refreshForeground(selectedPodcastId)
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
    val unread = inbox.unread.takeIf { inbox.owner == vm.repository.session.cacheScope() } ?: 0
    val navigation = vm.navigation
    val page = navigation.page
    val destination = navigation.layers.last()
    val player = destination as? LibraryLayer.Player
    val bookPlayer = destination as? LibraryLayer.BookPlayer
    val settings = destination is LibraryLayer.Settings
    val assistantOpen = navigation.screen == LibraryLayer.Assistant
    val expanded = player != null
    val bookExpanded = bookPlayer != null
    var queue by page.queue
    var lyrics by page.lyrics
    fun openSettings() { navigation.layers.add(LibraryLayer.Settings()) }
    fun openBookPlayer(chapters: Boolean = false) { navigation.layers.add(LibraryLayer.BookPlayer(chapters)) }
    var outputPicker by rememberSaveable { mutableStateOf<OutputPicker?>(null) }
    var assistantBottomPx by remember { mutableIntStateOf(0) }
    var catalogBottomPx by remember { mutableIntStateOf(0) }
    var settingsBottomPx by remember { mutableIntStateOf(0) }
    var readerModelsLanguage by rememberSaveable { mutableStateOf<String?>(null) }
    val bookState by vm.bookPlayback.state.collectAsStateWithLifecycle()
    val castState by vm.cast.state.collectAsStateWithLifecycle()
    val remoteTrackId = castState.remoteTrackId
    val shownTrack = castState.displayedTrack(state.current)
    val hasPlayback = shownTrack != null || remoteTrackId != null
    val playerState = if (remoteTrackId == null) {
        if (castState.isCasting && state.playbackError != null) state.copy(playbackError = null) else state
    } else state.copy(
        current = shownTrack,
        playing = castState.activeState?.state == "playing",
        buffering = castState.activeState?.state == "buffering",
        duration = castState.activeState?.durationMs?.takeIf { it > 0 } ?: shownTrack?.durationMs ?: 0L,
        playbackQuality = "",
        playbackError = null,
    )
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
        if (bookState.book == null && bookExpanded) navigation.pop()
    }
    var feature by remember { mutableStateOf<String?>(null) }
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
    var splitTrack by remember(state.server, state.account?.id) { mutableStateOf<Track?>(null) }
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
    var playlistTracksToAdd by remember(state.serverSelection, state.account?.id) { mutableStateOf<List<Track>?>(null) }
    var featureAlbum by remember { mutableStateOf<Album?>(null) }
    var localError by remember { mutableStateOf<String?>(null) }
    fun collapsePlayer() {
        vm.cancelAlbumNavigation()
        vm.playerLandscape.value = false
        queue = false
        navigation.pop()
        if (state.current?.isPodcast == true) {
            lyrics = false
            vm.openPlayingPodcast()
        }
        player?.feature?.let { feature = it }
    }
    fun openTrackAlbum(track: Track) {
        actions = null
        vm.openTrackAlbum(track)
    }
    fun openTrackArtist(track: Track, name: String, role: String = "artist") {
        actions = null
        vm.openArtistName(name, role, track.libraryId)
    }
    val scope = rememberCoroutineScope()
    val playerVisibleState = remember { MutableTransitionState(false) }
    // Collapse first, then open the show after the overlay's exit animation so
    // catalog navigation does not start mid-slide.
    var openShowGeneration by remember { mutableIntStateOf(0) }
    fun openPlayingShowFromPlayer() {
        vm.cancelAlbumNavigation()
        vm.playerLandscape.value = false
        navigation.pop()
        queue = false
        lyrics = false
        val generation = ++openShowGeneration
        scope.launch {
            snapshotFlow { playerVisibleState.isIdle && !playerVisibleState.currentState }
                .first { it }
            if (generation != openShowGeneration || navigation.layers.last() is LibraryLayer.Player) return@launch
            vm.openPlayingPodcast()
        }
    }
    val mutationSnackbar = remember { SnackbarHostState() }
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
    val tabReselections = remember { MutableSharedFlow<String>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST) }
    var focusSearch by remember { mutableStateOf(false) }
    val wideWorkspace = wideWorkspace()
    val rail = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad || wideWorkspace
    val canUseWorkbench = state.canUseWorkbench()
    LaunchedEffect(canUseWorkbench, page) {
        if (!canUseWorkbench) navigation.layers.remove(LibraryLayer.Workbench)
    }
    val focusManager = LocalFocusManager.current
    fun selectTab(tab: String) {
        val shortcut = navigation.screen == LibraryLayer.Assistant || navigation.screen == LibraryLayer.Workbench
        if (tab == "assistant" || tab == "workbench") {
            val next = if (tab == "assistant") LibraryLayer.Assistant else LibraryLayer.Workbench
            if (next == navigation.screen) return
            vm.cancelCollectionPlayback()
            focusManager.clearFocus()
            if (shortcut) navigation.layers[navigation.layers.lastIndex] = next else navigation.layers.add(next)
            return
        }
        val current = vm.state.value.tab
        if (shortcut) {
            navigation.pop()
            if (tab == current) return
        }
        if (tab != current) vm.navigate(tab)
        else if (tab == "podcast" || tab == "books" || !vm.returnToCatalogHome()) tabReselections.tryEmit(tab)
    }
    val activity = LocalActivity.current as? com.wildstring.app.MainActivity
    val findMusic by rememberUpdatedState {
        exitTrackSelection()
        vm.playerLandscape.value = false
        navigation.layers.subList(1, navigation.layers.size).clear()
        queue = false
        lyrics = false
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
    LaunchedEffect(hasAI, page) {
        if (!hasAI) navigation.layers.remove(LibraryLayer.Assistant)
    }
    var assistantEntry by rememberSaveable { mutableStateOf<AssistantEntry?>(null) }
    fun askAssistant(entry: AssistantEntry) {
        assistantEntry = entry
        selectTab("assistant")
    }
    // Only the queue observes upward pulls. Downward pulls affect placement and drawing.
    val queuePull = remember { mutableFloatStateOf(0f) }
    val playerDismissY = remember { mutableFloatStateOf(0f) }
    val playerSettle = remember { mutableStateOf<Job?>(null) }
    val dragReturn = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    fun settlePlayerDrag() {
        playerSettle.value?.cancel()
        if (playerDismissY.floatValue > 0f) playerSettle.value = scope.launch {
            animate(playerDismissY.floatValue, 0f, animationSpec = dragReturn) { value, _ ->
                playerDismissY.floatValue = value.coerceAtLeast(0f)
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
    val showPlayer = expanded && hasPlayback
    val showBookPlayer = bookExpanded && bookState.book != null
    val playerOpen = showPlayer || showBookPlayer
    val retryStart = castState.retryStart
    val failure = when {
        castState.isCasting -> castState.directPlaybackNotice
        useBook -> bookState.error
        else -> state.playbackError
    }
    val retryLabel = stringResource(R.string.retry)
    val localPlayerOpen = playerOpen && retryStart == null
    val failedItem: Any? = retryStart ?: if (useBook) bookState.book?.id to bookState.index else state.entryId
    var presented by remember(failure, failedItem) { mutableStateOf(false) }
    LaunchedEffect(failure, failedItem, outputPicker, localPlayerOpen, castState.busy) {
        if (failure == null || castState.busy || presented) return@LaunchedEffect
        // An expanded local player or an open picker already owns the retry action.
        presented = true
        if (outputPicker != null || localPlayerOpen) return@LaunchedEffect
        if (mutationSnackbar.showSnackbar(failure, retryLabel, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
            when {
                retryStart != null -> vm.cast.retryStart(retryStart)
                useBook -> vm.bookPlayback.retryPlayback(bookState)
                else -> vm.retryPlayback(state.entryId)
            }
        }
    }
    LaunchedEffect(playerOpen) {
        if (playerOpen) {
            playerFocus.requestFocus()
            settlePlayerDrag()
        } else queuePull.floatValue = 0f
    }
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
        val motionAllowed = preferences.interfaceAnimations && playbackMotionAllowed()
        val heightPx = constraints.maxHeight.toFloat()
        PredictiveBackHandler(enabled = playerOpen) { events ->
            try {
                events.collect { if (motionAllowed) updatePlayerDrag(it.progress * heightPx, true) }
                if (bookExpanded) navigation.pop() else collapsePlayer()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                settlePlayerDrag()
                throw cancelled
            }
        }
        val playerLandscape by vm.playerLandscape.collectAsStateWithLifecycle()
        BackHandler(enabled = expanded && playerLandscape) { vm.playerLandscape.value = false }
        BackHandler(enabled = expanded && lyrics && !wide && state.current?.isPodcast != true) { lyrics = false }
        BackHandler(enabled = bookPlayer?.chapters == true) { bookPlayer?.chapters = false }
        BackHandler(enabled = queue) { queue = false }
        val offer = state.handoff?.takeUnless {
            state.readingBook || state.playing || state.buffering || bookState.playing || bookState.buffering || castState.isCasting
        }
        val bookActive = bookState.playing || bookState.buffering
        val showBookMini = bookState.book != null && showBookMiniPlayer(state, bookActive)
        val playerBar: @Composable () -> Unit = {
            if (showBookMini) {
                BookMiniPlayer(
                    vm, bookState,
                    onCast = { outputPicker = OutputPicker.Book },
                    onChapters = { openBookPlayer(true) },
                    expand = { openBookPlayer() },
                )
            } else {
                MiniPlayer(vm, state, onQueue = { queue = true }, onCast = { outputPicker = OutputPicker.Player }) {
                    navigation.openPlayer()
                }
            }
        }
        val settingsScreen: @Composable (LibraryLayer.Settings) -> Unit = { route ->
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
                SettingsScreen(vm, updater,
                    wide = rail && safeWidth >= 840.dp, foreground = settings,
                    initialSection = route.section, bottomBar = {
                        PlaybackDock(vm, offer, showBookMini || hasPlayback,
                            Modifier.onSizeChanged { settingsBottomPx = it.height }, player = playerBar)
                    }, back = vm::back)
            }
        }
        val searchEditor: @Composable (MusicState, Modifier) -> Unit = { current, modifier ->
            val requester = remember { FocusRequester() }
            LaunchedEffect(focusSearch) {
                if (focusSearch) {
                    requester.requestFocus()
                    focusSearch = false
                }
            }
            CatalogSearch(current.query, modifier = modifier.focusRequester(requester),
                horizontalPadding = if (rail) 0.dp else WildStringSpacing.discoveryGutter, search = vm::search)
        }
        val contentScreen: @Composable (LibraryLayer.Screen) -> Unit = { screen ->
            val assistant = screen == LibraryLayer.Assistant
            val workbench = screen == LibraryLayer.Workbench
            val readingBook = screen == LibraryLayer.Browser && state.tab == "books" && state.readingBook
            val showRail = rail && !readingBook
            val showLocal = if (showBookMini) !assistant || bookActive
                else remoteTrackId != null || (state.current != null && (!assistant || state.playing || state.buffering))
            val safe = WindowInsets.safeDrawing
            Scaffold(
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                bottomBar = {
                    if (!readingBook) PlaybackDock(
                        vm, offer, showLocal,
                        Modifier.windowInsetsPadding(safe.only(WindowInsetsSides.Horizontal))
                            .padding(start = if (rail) CatalogRailWidth else 0.dp).onSizeChanged {
                                if (assistant) assistantBottomPx = it.height else catalogBottomPx = it.height
                            },
                        navigation = if (rail || assistant) null else ({ BottomItems(state.tab, ::selectTab) }),
                        // The workbench and assistant already reserve the dock's full height.
                        overContent = !workbench && !assistant,
                        player = playerBar,
                    )
                },
            ) { padding ->
                Row(Modifier.fillMaxSize()) {
                    if (showRail) {
                        val railColor = MaterialTheme.colorScheme.surfaceContainerLow
                        NavigationRail(
                            containerColor = railColor,
                            windowInsets = safe.only(WindowInsetsSides.Top),
                            modifier = Modifier.background(railColor).windowInsetsPadding(safe.only(WindowInsetsSides.Start))
                                .width(CatalogRailWidth).testTag("navigation-rail"),
                        ) {
                            Column(Modifier.fillMaxHeight().windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                                .verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(painterResource(R.drawable.ic_wildstring), null, Modifier.padding(top = 20.dp, bottom = 16.dp).size(36.dp), tint = Color.Unspecified)
                                RailItems(if (assistant || workbench) "" else state.tab, ::selectTab)
                                Spacer(Modifier.height(WildStringSpacing.group))
                                Spacer(Modifier.weight(1f))
                                Column(
                                    Modifier.padding(bottom = 12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    if (wideWorkspace && canUseWorkbench) NavigationRailItem(
                                        selected = workbench, onClick = { selectTab("workbench") },
                                        modifier = Modifier.testTag("nav-workbench"),
                                        icon = { Icon(Icons.AutoMirrored.Filled.FactCheck, null) },
                                        label = { Text(stringResource(R.string.nav_workbench), maxLines = 1) },
                                    )
                                    if (hasAI) IconToggleButton(
                                        checked = assistant, onCheckedChange = { selectTab("assistant") },
                                        modifier = Modifier.testTag("nav-assistant"),
                                    ) {
                                        Icon(Icons.Default.AutoAwesome, stringResource(R.string.nav_assistant))
                                    }
                                    IconButton({ feature = "notifications" }, Modifier.testTag("open-notifications")) {
                                        BadgedBox(badge = { if (unread > 0) Badge { Text(if (unread > 99) "99+" else unread.toString()) } }) {
                                            Icon(Icons.Default.NotificationsNone, stringResource(R.string.notifications))
                                        }
                                    }
                                    ProfileButton(vm) {
                                        if (assistant || workbench) navigation.pop()
                                        vm.openPersonalPage()
                                    }
                                    IconButton(::openSettings, Modifier.testTag("rail-settings")) {
                                        Icon(Icons.Default.Settings, stringResource(R.string.settings_title))
                                    }
                                }
                            }
                        }
                    }
                    // The rail has already moved the content past any cutout on its side.
                    val content = if (showRail) Modifier.consumeWindowInsets(safe.only(WindowInsetsSides.Start)) else Modifier
                    val fixedInsets = when {
                        workbench -> Modifier.windowInsetsPadding(safe.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                            .padding(padding).consumeWindowInsets(padding).imePadding()
                        assistant -> Modifier.windowInsetsPadding(safe.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        else -> Modifier
                    }
                    Box(Modifier.weight(1f).fillMaxHeight().then(content).then(fixedInsets)) {
                        if (workbench) {
                            if (canUseWorkbench) PadWorkbench(vm)
                        } else if (assistant) {
                            CompositionLocalProvider(LocalCatalogBottomPadding provides padding.calculateBottomPadding()) {
                                MobileAssistantPage(vm, assistantEntry, { assistantEntry = null }, unread,
                                    onNotifications = if (rail) null else ({ feature = "notifications" }),
                                    onSettings = if (rail) null else ::openSettings,
                                    onBack = if (rail) null else vm::back) {
                                    navigation.openPlayer()
                                }
                            }
                        } else {
                            CompositionLocalProvider(LocalCatalogBottomPadding provides padding.calculateBottomPadding()) {
                                val catalogHeader: @Composable (MusicState) -> Unit = { state ->
                                    if (!assistant && !readingBook && (!rail || state.canGoBack || state.tab in setOf("search", "library", "podcast")) &&
                                        (state.tab != "podcast" || rail || vm.navigation.podcastPage.panes.size == 1)
                                    ) {
                                        CatalogTopBar(
                                            vm = vm,
                                            state = state,
                                            back = vm::back,
                                            settings = ::openSettings,
                                            unread = unread,
                                            notifications = if (rail) null else ({ feature = "notifications" }),
                                            openSearch = findMusic.takeIf { state.isMusicRoot },
                                            homeSearch = if (rail && state.tab == "search" && state.collection == null && state.kind != "recent") {
                                                { searchEditor(state, Modifier.weight(1f)) }
                                            } else null,
                                            assistant = if (!rail && hasAI) ({ selectTab("assistant") }) else null,
                                            personal = if (!rail && state.tab != "profile") vm::openPersonalPage else null,
                                            showSettings = !rail,
                                        )
                                    }
                                }
                                LibraryNavDisplay(navigation, motionAllowed, vm::back, podcastPage = {
                                    BrowseShell(showGlow = !rail && vm.navigation.podcastPage.panes.size == 1, header = { catalogHeader(state) }) {
                                        PodcastChannelPage(vm, tabReselections, Modifier.fillMaxSize(),
                                            foreground = it == page && destination == LibraryLayer.Browser)
                                    }
                                }, shelf = { entry ->
                                    BookshelfScreen(
                                        foreground = entry == page && destination == LibraryLayer.Browser && !queue && feature == null,
                                        libraryMenu = { scan ->
                                            LibraryMoreMenu(
                                                vm, scan,
                                                onAssistant = if (!rail && hasAI) ({ selectTab("assistant") }) else null,
                                                unread = if (rail) 0 else unread,
                                                onNotifications = if (rail) null else ({ feature = "notifications" }),
                                                onSettings = if (rail) null else ::openSettings,
                                            )
                                        },
                                        onAsk = if (hasAI) ::askAssistant else null,
                                        vm = vm,
                                        suppressSystemBars = bookExpanded,
                                        openHandwritingModels = { lang -> readerModelsLanguage = lang },
                                        onCloseDetail = { if (navigation.selected != "books") vm.back() },
                                        onExpandBookPlayer = { openBookPlayer() },
                                    )
                                }) { entry ->
                                    // Both pages compose while a gesture is in flight. Render each from its own query.
                                    val current = entry == page
                                    val state = if (current) state else remember(entry) {
                                        vm.catalogState(state, entry.query, !entry.libraryFilter && navigation.stacks.values.none { it.first() == entry })
                                    }
                                    val albumId = state.albumFilter ?: state.collectionId?.takeIf { state.collection == "albums" }
                                    val albumDetail = if (current) albumDetail else albumId?.let { remember(entry) { AlbumDetailState(vm.cachedAlbumDetail(it)) } }
                                    val selection = selectedTracks.takeIf { current }
                                    val replaceTabs = selection != null && rail && !state.canGoBack &&
                                        state.tab == "library" && state.collection == null
                                    val pullRefresh = rememberPullToRefreshState()
                                    val viewports = rememberSaveableStateHolder()
                                    BrowseShell(showGlow = albumDetail == null, header = {
                                        if (selection != null) {
                                            val count = selection.count(state.total)
                                            fun useTracks(accept: suspend (List<Track>) -> Unit) {
                                                selectionJob = scope.launch {
                                                    selectionBusy = true
                                                    try {
                                                        accept(selection.resolve(state.window, state.total, state.albumEditions) { vm.collectTracksForSelection() })
                                                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                                    catch (e: Exception) { localError = friendlyError(e) }
                                                    finally { selectionBusy = false }
                                                }
                                            }
                                            Box {
                                                TopAppBar(
                                                    modifier = if (replaceTabs) Modifier.height(CATALOG_TOOLBAR_HEIGHT) else Modifier,
                                                    title = { Text(stringResource(R.string.pl_tools_selected_count, count),
                                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                        style = WildStringType.numeric(MaterialTheme.typography.titleMedium)) },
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
                                                            useTracks { playlistTracksToAdd = it }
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
                                                if (selectionBusy) WildProgressBar(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
                                            }
                                        } else catalogHeader(state)
                                    }, controls = {
                                        if (!replaceTabs && state.isMusicRoot) LibraryTabs(state.kind, vm::kind)
                                    }) {
                                        if (state.kind == "profile") {
                                            Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).padding(bottom = LocalCatalogBottomPadding.current),
                                                contentAlignment = Alignment.TopCenter) {
                                                Box(Modifier.widthIn(max = 720.dp)) {
                                                    ProfileFootprintCard(
                                                        state.account?.let { it.displayName?.takeIf(String::isNotBlank) ?: it.username }
                                                            ?: stringResource(R.string.nav_profile),
                                                        avatar = { AccountAvatar(vm, Modifier.size(56.dp)) },
                                                        shortcuts = {
                                                            ProfileShortcuts(vm) { route ->
                                                                if (route == "recent") vm.recent() else feature = route
                                                            }
                                                            if (!state.librariesSupported || state.libraries.any { it.displayed }) {
                                                                MobileShortcuts(music = true) { feature = it }
                                                            }
                                                        },
                                                    )
                                                }
                                            }
                                            return@BrowseShell
                                        }
                                        // Keep the editor outside query-keyed pages and discover/result branches.
                                        if (!rail && state.tab == "search" && state.collection == null && state.kind != "recent") {
                                            searchEditor(state, Modifier)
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
                                                        color = Muted, style = WildStringType.numeric(MaterialTheme.typography.labelMedium))
                                                }
                                            }
                                        }
                                        val splitAlbum = albumDetail != null && rail && wideEnough
                                        val playCatalog = tactile { vm.playCollection { navigation.openPlayer() } }
                                        val header: @Composable () -> Unit = {
                                            Column(Modifier.fillMaxWidth()) {
                                                if (albumDetail != null && !splitAlbum) AlbumDetailHeader(vm, albumDetail, state, rail, play = playCatalog, onAsk = if (hasAI) ::askAssistant else null) { showAlbumInfo = true }
                                                if (state.kind == "playlists") {
                                                    SectionHeader(stringResource(R.string.playlists), state.total.takeIf { state.hasContent },
                                                        Modifier.heightIn(min = WildStringSizes.touchTarget)) {
                                                        IconButton({ featurePlaylist = null; feature = "playlist" }) {
                                                            Icon(Icons.Default.Add, stringResource(R.string.playlist_new))
                                                        }
                                                    }
                                                    MissingTracks(vm, null)
                                                } else if (state.collection == "playlists") {
                                                    state.activePlaylist?.let { MissingTracks(vm, it) }
                                                }
                                                if (state.collection == "artists" && state.albumFilter == null) {
                                                    Column(Modifier.fillMaxWidth().padding(horizontal = if (state.kind == "albums") 0.dp else 16.dp)) {
                                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                            FilterPill(stringResource(R.string.albums), state.kind == "albums", { vm.kind("albums") })
                                                            FilterPill(stringResource(R.string.tracks), state.kind == "tracks", { vm.kind("tracks") })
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
                                                    if (state.query.isNotBlank() && !state.loading && state.error == null) Text(stringResource(R.string.album_count, state.total), Modifier.weight(1f).testTag("catalog-result-count"), color = Muted, style = WildStringType.numeric(MaterialTheme.typography.labelMedium), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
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
                                        val showRefreshIndicator = if (manualRefresh) state.loading else rememberDelayedLoading(state.loading && state.hasContent, 320)
                                        Box(Modifier.weight(1f)) {
                                            PullToRefreshBox(isRefreshing = showRefreshIndicator, onRefresh = { refreshCatalog() },
                                                modifier = Modifier.fillMaxSize().clipToBounds().testTag("catalog-refresh-area").semantics {
                                                    customActions = listOf(CustomAccessibilityAction(resources.getString(R.string.refresh_page)) {
                                                        refreshCatalog()
                                                    })
                                                }, state = pullRefresh,
                                                indicator = { WildRefreshIndicator(showRefreshIndicator, pullRefresh, Modifier.align(Alignment.TopCenter)) }) {
                                                viewports.SaveableStateProvider(state.kind) {
                                                    key(state.contentKey) {
                                                        if (state.kind == "discover") DiscoveryPage(vm, if (current) playerState else state, tabReselections,
                                                            openDisplay = { navigation.layers.add(LibraryLayer.Settings(SettingsSection.Content)) },
                                                            openFeature = { feature = it },
                                                            openPlayer = { navigation.openPlayer() },
                                                            openBook = { book, resume ->
                                                                if (resume && book.resumeKind == "listening") {
                                                                    vm.bookPlayback.open(book)
                                                                    openBookPlayer()
                                                                } else {
                                                                    vm.openBookDetail(book.id, resumeReading = resume)
                                                                }
                                                            },
                                                            albumActions = { albumActions = it }, trackActions = { actions = SongActionTarget(it, fromPlayer = false) })
                                                        else Row(Modifier.fillMaxSize()) {
                                                            if (splitAlbum) {
                                                                Surface(Modifier.width(((safeWidth - CatalogRailWidth) * .3f).coerceIn(240.dp, 300.dp))
                                                                    .fillMaxHeight().testTag("album-side"), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                                                                    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = LocalCatalogBottomPadding.current)) {
                                                                        AlbumDetailHeader(vm, albumDetail, state, rail, side = true, play = playCatalog, onAsk = if (hasAI) ::askAssistant else null) { showAlbumInfo = true }
                                                                    }
                                                                }
                                                                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                                            }
                                                            Box(Modifier.weight(1f)) {
                                                                CatalogBrowser(vm, state, tabReselections, header, foreground = current,
                                                                    play = { track, index -> vm.playCollection(track.id, index) { navigation.openPlayer() } },
                                                                    albumArtist = albumDetail?.album?.artists?.singleOrNull(),
                                                                    actions = {
                                                                        actions = SongActionTarget(it, fromPlayer = false)
                                                                    }, select = ::selectTracks, selection = selection, selectionEnabled = !selectionBusy, toggleSelection = ::toggleTrackSelection, playlistActions = { playlistActions = it }, albumActions = { albumActions = it })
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
        playerVisibleState.targetState = showPlayer
        val bookVisibleState = remember { MutableTransitionState(false) }
        bookVisibleState.targetState = showBookPlayer
        PlayerTransitionLayout(
            expanded = playerOpen, motion = motionAllowed, drag = playerDismissY,
            music = !useBook && !bookVisibleState.currentState && playerState.current?.isPodcast == false,
        ) { base ->
            Box(
                base.fillMaxSize()
                    .then(if (playerOpen) Modifier.clearAndSetSemantics {} else Modifier)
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
                val baseVisible = !playerOpen
                CompositionLocalProvider(LocalWaveformMotion provides (baseVisible && motionAllowed)) {
                    LibraryScreenDisplay(navigation, motionAllowed, vm::back,
                        settings = settingsScreen,
                        assistant = { contentScreen(LibraryLayer.Assistant) },
                        workbench = { contentScreen(LibraryLayer.Workbench) },
                        browser = { contentScreen(LibraryLayer.Browser) },
                        assistantOnRail = rail,
                    )
                }
                BackHandler(enabled = destination == LibraryLayer.Browser && selectedTracks != null, onBack = ::exitTrackSelection)
            }
            PlayerOverlay(bookVisibleState, motionAllowed) {
                DisposableEffect(Unit) { onDispose { playerSettle.value?.cancel(); playerDismissY.floatValue = 0f } }
                BookAudioPlayerScreen(
                    vm = vm,
                    onDragOffset = if (motionAllowed) ::updatePlayerDrag else { _, _ -> },
                    bookState = bookState,
                    wide = wideEnough && bookHeight >= wideMinHeight,
                    chaptersSheetOpen = bookPlayer?.chapters == true,
                    onCast = { outputPicker = OutputPicker.Book },
                    onChaptersSheetChange = { bookPlayer?.chapters = it },
                    onDismiss = navigation::pop,
                    onOpenBook = { bookId ->
                        navigation.pop()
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
                        onUpdateDrag = if (motionAllowed) ::updatePlayerDrag else { _, _ -> },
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
        val externalEbook by vm.pendingExternalEbook.collectAsStateWithLifecycle()
        externalEbook?.let { pending ->
            if (state.connected && state.account != null) {
                ExternalEbookImportDialog(vm, pending, state.account.isOwner, vm::clearExternalEbookImport)
            }
        }
        // Overlay keeps PdfReader alive underneath so page, zoom, and ink.selection survive returning from Settings.
        readerModelsLanguage?.let { lang ->
            BackHandler(enabled = true) { readerModelsLanguage = null }
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
                SettingsScreen(
                    vm = vm,
                    updater = updater,
                    wide = rail && safeWidth >= 840.dp,
                    initialSection = SettingsSection.Storage,
                    highlightLanguage = lang,
                ) { readerModelsLanguage = null }
            }
        }
    }
    val playerFeedback = playerOpen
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
                navigation.openPlayer(feature, showQueue = target == "queue")
                feature = null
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
    playlistActions?.let { playlist -> ModalBottomSheet(
        onDismissRequest = { playlistActions = null },
        properties = systemBarSheetProperties(),
    ) {
        DialogSystemBars()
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
        Spacer(Modifier.height(WildStringSpacing.page))
    } }
    albumActions?.let { album -> AlbumActionsSheet(
        vm = vm,
        album = album,
        onDismiss = { albumActions = null },
        onAddPlaylist = { tracks ->
            albumActions = null
            playlistTracksToAdd = tracks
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
            onMore = { actions = target }, onPlaylist = { playlistTracksToAdd = listOf(track) },
            onArtist = { name, role -> openTrackArtist(track, name, role) },
            onTag = vm::openTagFilter,
            onGenre = vm::openGenreFilter,
            onLabel = vm::openLabelFilter,
        )
    }
    splitTrack?.let { track ->
        if (!state.canSplit(track)) LaunchedEffect(track) { splitTrack = null }
        else if (track.isSplit) UnsplitDialog(vm, track) { splitTrack = null }
        else TrackSplitPanel(vm, track) { splitTrack = null }
    }
    actions?.let { target ->
        val track = target.track
        SongActionsSheet(
            vm, target, state, shownTrack,
            onSplit = { actions = null; splitTrack = track },
            onDismiss = { actions = null },
            onAlbum = { openTrackAlbum(track) },
            onArtist = { openTrackArtist(track, it) },
            onInfo = { actions = null; trackInfoTarget = target },
            onSleep = { sleepDialog = true; actions = null },
            onToggleLyrics = { lyrics = !lyrics; actions = null },
            onSelect = { selectTracks(track) },
            onFeature = { featureTrack = track; feature = it; actions = null },
            onPlaylist = { actions = null; playlistTracksToAdd = listOf(track) },
            onRemove = { playlist ->
                actions = null
                scope.launch {
                    try { vm.removePlaylistTrack(track, playlist) }
                    catch (e: Exception) { localError = friendlyError(e) }
                }
            },
        )
    }
    playlistTracksToAdd?.let { tracks ->
        PlaylistAddDialog(vm, tracks) { playlistTracksToAdd = null }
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
    fun albumAction(apply: suspend () -> Boolean) {
        scope.launch { action.run { if (apply()) onDismiss() } }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("album-actions-sheet"),
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        sheetGesturesEnabled = false,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        properties = systemBarSheetProperties(),
        dragHandle = null,
    ) {
        DialogSystemBars()
        CatalogSheetEscape(onDismiss)
        MusicSheetHeader(vm, album.id, album.coverTrackId, album.title, stringResource(R.string.album_actions_close), onDismiss) {
            val artist = album.artists.joinToString(" / ")
            Text(listOf(artist, stringResource(R.string.track_count, album.trackCount)).filter(String::isNotBlank).joinToString(" · "),
                style = WildStringType.numeric(MaterialTheme.typography.bodyMedium), color = Muted,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).verticalScroll(rememberScrollState(), overscrollEffect = null)) {
            ActionStatus(action)
            SongAction(stringResource(R.string.album_play), Icons.Default.PlayArrow, onClick = tactile {
                albumAction { vm.playAlbumTracks(albumQuery) }
            })
            SongAction(stringResource(R.string.play_next), Icons.AutoMirrored.Filled.PlaylistPlay, onClick = tactile {
                albumAction { vm.enqueueAlbumTracks(albumQuery, next = true).also { if (it) vm.notify(resources.getString(R.string.queued_next)) } }
            })
            SongAction(stringResource(R.string.queue_add), Icons.AutoMirrored.Filled.QueueMusic, onClick = tactile {
                albumAction { vm.enqueueAlbumTracks(albumQuery).also { if (it) vm.notify(resources.getString(R.string.queued_added)) } }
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
            Spacer(Modifier.height(WildStringSpacing.page))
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
private fun MobileAssistantPage(vm: MusicViewModel, entry: AssistantEntry?, consumed: () -> Unit, unread: Int, onNotifications: (() -> Unit)?, onSettings: (() -> Unit)?, onBack: (() -> Unit)? = null, onPlayer: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    var draft by remember { mutableStateOf<String?>(null) }
    AgentChat(vm, onNotifications, onSettings, unread,
        onPlayer = onPlayer.takeIf { state.current != null && !state.playing && !state.buffering },
        onBack = onBack, incoming = entry, consumed = consumed, standalone = true) { draft = it }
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
    ContentDestination("search", R.string.nav_home, Icons.Default.Home,
        R.drawable.ic_nav_home, R.drawable.ic_nav_home_selected),
    ContentDestination("library", R.string.nav_music, Icons.Default.LibraryMusic,
        R.drawable.ic_nav_music, R.drawable.ic_nav_music_selected),
    ContentDestination("podcast", R.string.nav_podcast, Icons.Default.Podcasts,
        R.drawable.ic_nav_podcast, R.drawable.ic_nav_podcast_selected),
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
}

@Composable
internal fun BottomItems(current: String, select: (String) -> Unit) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val feedback = LocalTactileFeedback.current
    val colors = MaterialTheme.colorScheme
    val tabFeedback = ListFeedback(colors.onSurface, colors.primary, showPress = false)
    Row(Modifier.fillMaxWidth().height(WildStringSizes.touchTarget).selectableGroup().testTag("bottom-navigation")) {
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
    val scrimColor = MaterialTheme.colorScheme.scrim
    val animatedQueuePopupProgress = animateFloatAsState(
        targetValue = if (floatingQueue && queue) 1f else 0f,
        animationSpec = if (motionAllowed) WildStringMotion.stage else snap(),
        label = "queue-popup-progress",
    )
    val popupExiting by remember(animatedQueuePopupProgress) { computedStateOf { animatedQueuePopupProgress.value > 0.001f } }
    if (floatingQueue && (queue || motionAllowed && popupExiting)) {
        val darkAppearance = LocalDarkAppearance.current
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
                shape = WildStringShapes.floatingPanel,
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
        animationSpec = if (!motionAllowed || isActivelyDraggingQueue) snap() else MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "queue-sheet-reveal",
    )
    val sheetRevealed by remember(animatedQueueRevealPx) { computedStateOf { animatedQueueRevealPx.value > 0.5f } }
    fun revealPx() = if (motionAllowed) animatedQueueRevealPx.value else targetQueueRevealPx
    if (usePhoneQueueSheet && (queue || if (motionAllowed) sheetRevealed else targetQueueRevealPx > 0.5f)) {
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
                    val reveal = (revealPx() / maxQueueSheetPx).coerceIn(0f, 1f)
                    drawRect(scrimColor, alpha = reveal * 0.45f)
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
                        translationY = (sheetH - revealPx()).coerceAtLeast(0f)
                    }
                    .pointerInput(Unit) { detectTapGestures {} },
                shape = WildStringShapes.bottomSheet,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Box(
                        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp)
                            .then(queueDismissModifier),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(width = 36.dp, height = 4.dp).clip(WildStringShapes.pill).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)))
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

@Composable
internal fun TrackRow(vm: MusicViewModel, primary: Track, track: Track, state: MusicState, index: Int, indexed: Boolean, play: () -> Unit, actions: () -> Unit, columns: Boolean = false, albumArtist: String? = null, select: (() -> Unit)? = null, checked: Boolean? = null, selectionEnabled: Boolean = true, toggle: () -> Unit = {}) {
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
                WildSpinner(SpinnerSize.Sm16, Modifier.semantics { contentDescription = label })
            }
        }
        if (album) Box(Modifier.widthIn(min = 30.dp), contentAlignment = Alignment.Center) {
            if (preparing) preparingIndicator() else if (current) PlaybackIndicator(state.playing, state.buffering)
            else Text(track.albumNumber(), color = Muted, style = WildStringType.numeric(MaterialTheme.typography.bodySmall), fontSize = size.artistSp.sp, lineHeight = size.artistLineSp.sp)
        } else Box(Modifier.size(size.coverDp.dp).clip(WildStringShapes.cover).testTag("track-cover-$index"), contentAlignment = Alignment.Center) {
            Cover(vm, track, track.title, Modifier.fillMaxSize())
            if (preparing) preparingIndicator() else if (current) {
                // Keep artwork legible while maintaining contrast for the active indicator.
                Box(Modifier.size(26.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = .90f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    PlaybackIndicator(state.playing, state.buffering)
                }
            }
        }
        Column(Modifier.weight(if (columns) 2.4f else 1f).padding(start = 14.dp, end = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(track.title, Modifier.weight(1f, fill = false).testTag("track-title-$index"),
                    color = if (!track.isAvailable) Muted else if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                    style = MaterialTheme.typography.bodyLarge, fontSize = size.titleSp.sp, lineHeight = size.titleLineSp.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!track.version.isNullOrBlank() || (album && primary.alternates.isNotEmpty()))
                    TrackEdition(vm, primary, track, index, album && checked == null)
            }
            if (album && checked == null) primary.splitGroup?.let { SplitGroupMenu(vm, state, it, index) }
            val subtitle = listOfNotNull(track.unavailableReason, if (album && state.discs.size > 1 && state.sort !in listOf("title", "track_number")) "Disc ${track.discNumber ?: 1}" else null, if (!columns && !sameArtist) track.artist else null, metric).joinToString(" · ")
            if (subtitle.isNotBlank()) Text(subtitle, Modifier.testTag("track-subtitle-$index"), color = Muted,
                style = MaterialTheme.typography.bodySmall, fontSize = size.artistSp.sp, lineHeight = size.artistLineSp.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (columns) {
            TrackMetadataColumns(vm, track, "track", index.toString(), selectionMode = checked != null, showAlbum = !album)
            Text(formatTime(track.durationMs), Modifier.width(52.dp).testTag("track-duration-$index"), color = Muted,
                style = WildStringType.numeric(MaterialTheme.typography.bodySmall), textAlign = TextAlign.End)
        }
        if (checked != null) {
            Box(Modifier.size(WildStringSizes.touchTarget), contentAlignment = Alignment.Center) { Checkbox(checked, null) }
        } else {
            if (columns) {
                FavoriteControl(track.loved, track.id in state.pendingFavorites,
                    modifier = Modifier.size(WildStringSizes.touchTarget).testTag("track-favorite-$index"),
                    unlovedTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .55f),
                ) { vm.favorite(track) }
            } else if (track.loved) {
                Icon(Icons.Default.Favorite, stringResource(R.string.favorite_saved),
                    Modifier.size(WildStringSizes.trackFavoriteMark).testTag("track-favorite-mark-$index"),
                    tint = MaterialTheme.colorScheme.primary)
            }
            IconButton(actions, Modifier.size(WildStringSizes.touchTarget).testTag("track-action-$index")) {
                Icon(Icons.Default.MoreVert, stringResource(R.string.track_actions_named, track.title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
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
                    FilterPill(
                        stringResource(label), active, { if (!active) onRoleSelected(key) },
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
                    WildMenuItem(
                        label = stringResource(label), selected = active,
                        modifier = Modifier.testTag("artist-role-option-$key"),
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
    if (!rememberDelayedLoading(preparing, 320)) {
        Icon(icon, null, size)
    } else {
        val label = stringResource(R.string.preparing)
        if (LocalWaveformMotion.current && playbackMotionAllowed()) {
            WildSpinner(SpinnerSize.Sm16, Modifier.semantics { contentDescription = label }, color = LocalContentColor.current)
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
        val countStyle = WildStringType.numeric(MaterialTheme.typography.labelMedium)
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
            // The speech keyboard changes the drawing insets, not the player orientation.
            val window = LocalWindowInfo.current.containerSize
            val twoColumns = window.width > window.height || with(LocalDensity.current) { window.width.toDp() >= 840.dp }
            PodcastPlayerScreen(vm, state, twoColumns, !queue,
                onBack, onDismiss, onUpdateDrag, onQueue, onSleep, onOpenShow, onCast)
        }
        return
    }
    var artworkPreview by rememberSaveable(track.id) { mutableStateOf(false) }
    val showArtwork = remember { { artworkPreview = true } }
    val dismissArtwork = remember { { artworkPreview = false } }
    val thresholdTick = { feedback(TactileKind.Tap) }
    val motionAllowed = preferences.interfaceAnimations && playbackMotionAllowed()
    val swipe = rememberTrackSwipe(track.id, motionAllowed)
    val canSwipeArtwork = !queue && (wide || !lyrics)
    val openQueueOnSwipeUp = { if (!queue) onQueue() }
    val swipeGestures = Modifier
        .dismissPlayerSwipe(canSwipeArtwork, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp)
        .trackSwipeGestures(
            enabled = canSwipeArtwork,
            onPrevious = tactile(vm::previous),
            onNext = tactile(vm::next),
            onDragOffset = swipe::onDragOffset,
        )
    Box(playerModifier) {
        ArtworkBackdrop(vm, track, lyrics = lyrics || wide)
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
            header()
            if (landscape) Row(Modifier.weight(1f).fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().testTag("player-visual-stage")
                    .pointerInput(onLyrics, showArtwork, queue) {
                        detectTapGestures(
                            onLongPress = { if (!queue) showArtwork() },
                            onTap = { onLyrics() },
                        )
                    }
                    .then(swipeGestures), contentAlignment = Alignment.Center) {
                    val visualSize = minOf(maxWidth, maxHeight)
                    LyricsStage(lyrics, motionAllowed) { showingLyrics ->
                        if (showingLyrics) LyricsPanel(vm, state, Modifier.fillMaxSize(), onLyrics, showArtwork)
                        else PlaybackVisual(vm, track, Modifier.size(visualSize), swipe, showArtwork, onLyrics)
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
                        Column(
                            Modifier.weight(1f).widthIn(max = PlayerColumnMaxWidth).fillMaxWidth(),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            BoxWithConstraints(
                                Modifier.weight(1f, fill = false).fillMaxWidth().testTag("player-visual-stage-tablet")
                                    .then(swipeGestures),
                                contentAlignment = Alignment.Center,
                            ) {
                                val visualSize = minOf(maxWidth, maxHeight)
                                PlaybackVisual(vm, track, Modifier.size(visualSize), swipe, showArtwork,
                                    clickLabel = stringResource(if (queue) R.string.close else R.string.pb_vis_view_artwork),
                                    onClick = if (queue) onQueue else showArtwork)
                            }
                            Spacer(Modifier.height(WildStringSizes.playerControlsGap))
                            PlaybackControls(
                                vm, state, onQueue, onCast, onAlbum, onArtist,
                                queueOpen = queue,
                                modifier = Modifier.dismissPlayerSwipe(true, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp),
                            )
                        }
                    }
                    val lyricsTarget = if (queue) 0f else 1f
                    val rightLyricsAlpha = if (motionAllowed) animateFloatAsState(
                        targetValue = lyricsTarget, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                        label = "player-split-lyrics-alpha",
                    ) else null
                    Column(
                        Modifier.weight(1.25f).fillMaxHeight().padding(top = 12.dp, bottom = 12.dp)
                            .graphicsLayer { alpha = if (detailsOpen) 0f else rightLyricsAlpha?.value ?: lyricsTarget }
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
                    .then(swipeGestures), contentAlignment = Alignment.Center) {
                    val visualSize = minOf(if (tabletWindow) 480.dp else 370.dp, maxWidth, maxHeight)
                    LyricsStage(lyrics, motionAllowed) { showingLyrics ->
                        if (showingLyrics) LyricsPanel(vm, state, Modifier.fillMaxSize().padding(top = 8.dp, bottom = 32.dp), onLyrics, showArtwork)
                        else PlaybackVisual(vm, track, Modifier.size(visualSize), swipe, showArtwork, onLyrics)
                    }
                }
                PlaybackControls(vm, state, onQueue, onCast, onAlbum, onArtist, queueOpen = queue, onInfo = onInfo, phone = !tabletWindow,
                    modifier = Modifier.align(Alignment.CenterHorizontally).widthIn(max = if (tabletWindow) 400.dp else 370.dp).dismissPlayerSwipe(true, onDismiss, onUpdateDrag, thresholdTick, openQueueOnSwipeUp))
            }
        }
        state.playbackError?.let { PlaybackErrorNotice(it) { vm.retryPlayback(state.entryId) } }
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
            style = WildStringType.numeric(MaterialTheme.typography.labelLarge),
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
    onArtist: (String) -> Unit, modifier: Modifier = Modifier, compact: Boolean = false, queueOpen: Boolean = false, onInfo: (() -> Unit)? = null, phone: Boolean = false) {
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
        Row(Modifier.fillMaxWidth().heightIn(min = titleHeight), verticalAlignment = Alignment.Bottom) {
            Box(Modifier.weight(1f).heightIn(min = 48.dp).then(titleAction).padding(end = 8.dp),
                contentAlignment = Alignment.BottomStart) {
                Text(track.title, fontSize = if (compact) 20.sp else 23.sp, lineHeight = if (compact) 24.sp else 28.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = if (compact) 1 else 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.playerElement("title"))
            }
            FavoriteControl(track.loved, track.id in state.pendingFavorites) { vm.favorite(track) }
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
                                }.padding(bottom = 12.dp),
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
                    Text(" · ", Modifier.padding(bottom = 12.dp), color = Muted, fontSize = 13.sp, maxLines = 1)
                    Row(
                        modifier = Modifier
                            .clip(WildStringShapes.inlineLink)
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { onAlbum() }
                            .testTag("player-album").padding(bottom = 12.dp),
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
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(bottom = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(state.playbackQuality, color = Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1,
                        modifier = Modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = .08f), WildStringShapes.badge)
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
            Spacer(Modifier.height(WildStringSpacing.inline))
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

/** Mode, previous, play/pause, next and queue. */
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
                Modifier.size(if (compact) 56.dp else 64.dp).testTag("music-play-pause"),
                enabled = castState?.waitingForDirectStart != true,
                colors = playbackButtonColors(),
            ) {
                val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
                Box(contentAlignment = Alignment.Center) {
                    if (castState?.waitingForDirectStart == true || rememberDelayedLoading(effectiveBuffering, 300)) {
                        WildSpinner(
                            SpinnerSize.Xl48, motionAllowed = motionAllowed,
                            color = LocalContentColor.current.copy(alpha = 0.88f),
                            trackColor = LocalContentColor.current.copy(alpha = 0.2f),
                        )
                    }
                    val playPauseIcon: @Composable (Boolean) -> Unit = { playing ->
                        Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) stringResource(R.string.pause) else stringResource(R.string.play), Modifier.size(if (compact) 28.dp else 32.dp).offset(x = if (playing) 0.dp else 1.dp))
                    }
                    if (!motionAllowed) {
                        playPauseIcon(effectivePlaying)
                    } else {
                        Crossfade(effectivePlaying, animationSpec = WildStringMotion.transport, label = "play-pause", content = playPauseIcon)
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
        val castErr = if (casting && !castState.busy) {
            when {
                castState.errorCode == "device_offline" -> stringResource(R.string.cast_device_offline)
                castState.directPlaybackNotice != null -> null
                !castState.error.isNullOrBlank() -> castState.error
                else -> null
            }
        } else null
        if (castErr != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(castErr, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.weight(1f))
            TextButton({ vm.selectCastLocal() }) { Text(stringResource(R.string.cast_back_to_local)) }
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
    val timeStyle = @Composable { text: String -> Text(text, color = Muted, style = WildStringType.numeric(LocalTextStyle.current), fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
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
            state.lyricsLoading && state.lyrics.lines.isEmpty() -> if (delayedSkeleton(true)) LyricsSkeleton()
            state.lyricsLoading -> {
                LyricViewport(state.lyrics, position, vm::seek, onBlank, Modifier.fillMaxSize(), onArtwork,
                    followDelayMs = preferences.lyricFollowSeconds * 1_000L, playing = state.playing,
                    lyricSize = preferences.lyricSize)
                WildProgressBar(Modifier.align(Alignment.TopCenter))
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
internal fun PlaybackErrorNotice(message: String, retry: () -> Unit) {
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp).padding(top = 64.dp),
        contentAlignment = Alignment.TopCenter) {
        Surface(
            modifier = Modifier.widthIn(max = PlayerColumnMaxWidth).fillMaxWidth().testTag("playback-error")
                .semantics { liveRegion = LiveRegionMode.Polite },
            shape = WildStringShapes.card,
            color = MaterialTheme.colorScheme.errorContainer,
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(tactile(retry)) {
                    Text(stringResource(R.string.retry), color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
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
internal fun showBookMiniPlayer(state: MusicState, bookPlaying: Boolean): Boolean =
    (state.bookBarActive || state.current == null) && (bookPlaying || (!state.playing && !state.buffering))
