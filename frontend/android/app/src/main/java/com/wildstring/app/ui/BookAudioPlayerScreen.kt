@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.wildstring.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import com.wildstring.app.ui.designsystem.WildStringMotion
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import com.wildstring.app.R
import com.wildstring.app.data.BookAudioChapter
import com.wildstring.app.data.BookSummary
import com.wildstring.app.data.formatTime
import com.wildstring.app.data.audioSections
import com.wildstring.app.data.filterAudioChapters
import com.wildstring.app.data.audioTimeRemaining
import com.wildstring.app.data.BookTimeline
import androidx.compose.runtime.saveable.rememberSaveable
import com.wildstring.app.ui.designsystem.WildStringShapes
import com.wildstring.app.ui.designsystem.searchFieldColors
import com.wildstring.app.ui.designsystem.WildStringSizes
import com.wildstring.app.ui.designsystem.WildStringSpacing

@Composable
internal fun BookCoverThumb(
    vm: MusicViewModel,
    book: BookSummary,
    modifier: Modifier = Modifier,
    shape: Shape = WildStringShapes.cover,
    monogramSize: TextUnit = 20.sp,
    cacheRevision: Int = 0,
) {
    val profile by vm.repository.session.profiles.collectAsStateWithLifecycle()
    val placeholderBg = MaterialTheme.colorScheme.surfaceVariant
    val monogramColor = MaterialTheme.colorScheme.onSurfaceVariant
    val monogram = book.title.trim().firstOrNull()?.uppercase() ?: "B"

    @Composable
    fun MonogramBox() {
        Box(
            Modifier.fillMaxSize().background(placeholderBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                monogram,
                fontWeight = FontWeight.Medium,
                fontSize = monogramSize,
                color = monogramColor,
            )
        }
    }

    Surface(
        modifier = modifier,
        shape = shape,
        color = placeholderBg,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        if (!book.hasCover) {
            MonogramBox()
        } else {
            val url = vm.repository.url("api", "v1", "books", book.id, "cover") + "?rev=$cacheRevision"
            SubcomposeAsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(url)
                    .memoryCacheKey("${profile.orEmpty()}:${book.id}:cover:$cacheRevision")
                    .crossfade(WildStringMotion.artworkFadeMillis)
                    .build(),
                imageLoader = vm.imageLoader,
                contentDescription = book.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                loading = { MonogramBox() },
                error = { MonogramBox() },
            )
        }
    }
}

@Composable
internal fun BookAudioPlayerScreen(
    vm: MusicViewModel,
    bookState: BookPlaybackState,
    wide: Boolean,
    chaptersSheetOpen: Boolean,
    onCast: () -> Unit,
    onChaptersSheetChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onOpenBook: (String) -> Unit,
    onDragOffset: (Float, Boolean) -> Unit = { _, _ -> },
) {
    val book = bookState.book ?: return
    val feedback = LocalTactileFeedback.current
    var moreMenu by remember { mutableStateOf(false) }
    var sleepDialog by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    val labels = listOfNotNull(
        stringResource(if (wide) R.string.books_chapters else R.string.pod_player_tab_cover),
        stringResource(R.string.pod_player_tab_transcript),
        if (LocalAssistantModels.current.isNotEmpty()) stringResource(R.string.book_ask_ai) else null,
    )
    val lastTab = labels.lastIndex
    var selectedTab by rememberSaveable(book.id) { mutableIntStateOf(0) }
    val tab = selectedTab.coerceAtMost(lastTab)
    val reading = !wide && tab != 0
    val chapterSearch = remember(book.id, chaptersSheetOpen, tab) { mutableStateOf<TextFieldState?>(null) }
    val switchTab: (Int) -> Unit = { selectedTab = it; feedback(TactileKind.Tap) }
    val canDismiss = !chaptersSheetOpen || wide
    val thresholdTick = { feedback(TactileKind.Tap) }
    val dismissScroll = rememberPlayerDismissScroll(canDismiss, onDismiss, onDragOffset, thresholdTick)

    BackHandler(true) {
        when {
            chaptersSheetOpen && !wide -> onChaptersSheetChange(false)
            sleepDialog -> sleepDialog = false
            reading -> selectedTab = 0
            else -> onDismiss()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag("book-audio-player"),
        color = MaterialTheme.colorScheme.background,
    ) {
        if (book.hasCover) ArtworkBackdrop(vm, vm.repository.url("api", "v1", "books", book.id, "cover") + "?rev=0")
        Row(
            Modifier.fillMaxSize().safeDrawingPadding()
                .padding(horizontal = if (wide) 24.dp else 20.dp)
                .padding(bottom = if (wide) 12.dp else 6.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                // Reserve both pairs of header actions and keep the row stable as models load.
                val centerWidth = minOf(maxWidth, 400.dp) - 48.dp * 4 - 8.dp
                val measurer = rememberTextMeasurer()
                val labelWidth = with(LocalDensity.current) {
                    labels.maxOf { measurer.measure(it, BookTabStyle, softWrap = false).size.width }.toDp()
                }
                val inlineTabs = !wide && centerWidth >= maxOf(48.dp, labelWidth + 12.dp) * 3
                Column(Modifier.widthIn(max = if (wide) Dp.Infinity else 400.dp).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    PlayerColumnHeader(
                        modifier = Modifier.testTag("book-player-header")
                            .dismissPlayerSwipe(canDismiss, onDismiss, onDragOffset, thresholdTick),
                        navigation = {
                            IconButton(tactile(onDismiss), Modifier.testTag("book-audio-collapse")) {
                                Icon(Icons.Default.KeyboardArrowDown, stringResource(R.string.player_collapse))
                            }
                            CastHeaderButton(vm, onCast)
                        },
                        center = if (inlineTabs) ({ BookTabs(labels, tab, switchTab, Modifier.width(centerWidth)) }) else null,
                        actions = {
                            IconButton(
                                tactile { sleepDialog = true },
                                Modifier.testTag("book-audio-sleep").semantics { selected = bookState.sleepMinutes > 0 },
                            ) {
                                Icon(
                                    Icons.Default.Bedtime, stringResource(R.string.books_sleep),
                                    tint = if (bookState.sleepMinutes > 0) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                                )
                            }
                            Box {
                                IconButton(tactile { moreMenu = true }, Modifier.testTag("book-audio-more")) {
                                    Icon(Icons.Default.MoreVert, stringResource(R.string.more_options))
                                }
                                DropdownMenu(moreMenu, { moreMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.books_stop_listening)) },
                                        leadingIcon = { Icon(Icons.Default.Stop, null) },
                                        modifier = Modifier.testTag("book-audio-stop"),
                                        onClick = tactile { moreMenu = false; confirmStop = true },
                                    )
                                }
                            }
                        },
                    )
                    if (!wide && !inlineTabs) BookTabs(labels, tab, switchTab)
                    BoxWithConstraints(Modifier.weight(1f).widthIn(max = if (wide) PlayerColumnMaxWidth else 400.dp).fillMaxWidth()
                        .playerTabSwipe(!wide, tab, lastTab, switchTab)
                        .then(if (reading) Modifier else Modifier.nestedScroll(dismissScroll))) {
                        val castHeight = if (bookState.casting) CastDevicePillMinHeight else 0.dp
                        // Leave room for two-line titles and the full transport, including its touch targets.
                        val coverHeight = (minOf(maxHeight * .47f, maxHeight - 368.dp) - castHeight)
                            .coerceIn(132.dp, 380.dp)
                        val scroll = rememberScrollState()
                        Column(
                            if (reading) Modifier.fillMaxSize().imePadding()
                            else Modifier.fillMaxWidth().verticalScroll(scroll).heightIn(min = maxHeight),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (reading) {
                                BookReadingPane(vm, bookState, tab, Modifier.weight(1f).fillMaxWidth()) { selectedTab = 1 }
                            } else BookPlayerCover(vm, book, bookState, coverHeight, onOpenBook)
                            if (!reading || WindowInsets.ime.getBottom(LocalDensity.current) == 0) {
                                BookPlayerTransport(
                                    vm, bookState, onCast,
                                    onOpenChapters = if (wide) null else ({ onChaptersSheetChange(true) }),
                                    compact = reading,
                                )
                            }
                        }
                    }
                }
            }
            if (wide) Box(Modifier.weight(1.25f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                Surface(
                    Modifier.widthIn(max = 760.dp).fillMaxSize().testTag("book-player-chapters-pane"),
                    shape = WildStringShapes.panel,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        Row(Modifier.fillMaxWidth().testTag("book-player-chapter-tools"), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) { BookTabs(labels, tab, switchTab) }
                            if (tab == 0) ChapterSearchButton(bookState.chapters.size, chapterSearch)
                        }
                        HorizontalDivider()
                        if (tab == 0) BookPlayerChapters(vm, bookState, chapterSearch, Modifier.fillMaxSize()) {}
                        else BookReadingPane(vm, bookState, tab, Modifier.fillMaxSize()) { selectedTab = 1 }
                    }
                }
            }
        }
    }

    if (chaptersSheetOpen && !wide) {
        ModalBottomSheet(
            onDismissRequest = { onChaptersSheetChange(false) },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(.72f)
                    .padding(horizontal = 16.dp),
            ) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("book-player-chapter-tools"), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.books_chapter_count, bookState.chapters.size),
                        Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    ChapterSearchButton(bookState.chapters.size, chapterSearch)
                }
                BookPlayerChapters(vm, bookState, chapterSearch, Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    onChaptersSheetChange(false)
                }
                Spacer(Modifier.height(WildStringSpacing.section))
            }
        }
    }

    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text(stringResource(R.string.books_stop_listening)) },
            text = { Text(stringResource(R.string.books_stop_listening_confirm)) },
            dismissButton = { TextButton({ confirmStop = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton({
                    confirmStop = false
                    vm.bookPlayback.stopAndClose()
                    onDismiss()
                }) { Text(stringResource(R.string.books_stop_listening)) }
            },
        )
    }

    if (sleepDialog) {
        AlertDialog(
            onDismissRequest = { sleepDialog = false },
            title = { Text(stringResource(R.string.books_sleep)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (bookState.sleepMinutes > 0) stringResource(R.string.sleep_remaining, bookState.sleepMinutes)
                        else stringResource(R.string.not_enabled),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(0, 15, 30, 45, 60).forEach { mins ->
                            val selected = bookState.sleepMinutes == mins && mins > 0
                            BookChoicePill(
                                label = if (mins == 0) stringResource(R.string.sleep_cancel) else stringResource(R.string.books_minutes, mins),
                                selected = selected,
                                onClick = {
                                    vm.bookPlayback.setSleep(mins)
                                    sleepDialog = false
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton({ sleepDialog = false }) { Text(stringResource(R.string.close)) }
            },
        )
    }
}

@Composable
private fun ColumnScope.BookPlayerCover(
    vm: MusicViewModel,
    book: BookSummary,
    bookState: BookPlaybackState,
    coverHeight: Dp,
    onOpenBook: (String) -> Unit,
) {
    val activeChapter = bookState.activeChapter
    Spacer(Modifier.weight(1f))
    BookCoverThumb(
        vm = vm,
        book = book,
        modifier = Modifier.playerElement("book-cover").height(coverHeight).aspectRatio(.72f).testTag("book-player-cover"),
        monogramSize = 42.sp,
    )
    Spacer(Modifier.height(WildStringSizes.coverTitleGap))
    Column(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(WildStringShapes.row)
            .clickable(onClick = tactile { onOpenBook(book.id) })
            .testTag("book-player-open-detail"),
        verticalArrangement = Arrangement.spacedBy(WildStringSizes.titleCreditGap, Alignment.CenterVertically),
    ) {
        Text(
            book.title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val subtitle = listOfNotNull(activeChapter?.title, book.authors.joinToString(" · ").takeIf { it.isNotBlank() }).joinToString(" · ")
        if (subtitle.isNotEmpty()) Text(
            subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    Spacer(Modifier.weight(1f))
}

@Composable
private fun ColumnScope.BookPlayerTransport(
    vm: MusicViewModel,
    bookState: BookPlaybackState,
    onCast: () -> Unit,
    onOpenChapters: (() -> Unit)?,
    compact: Boolean,
) {
    val activeChapter = bookState.activeChapter
    val previousChapter = remember(bookState.chapters, bookState.index) {
        bookState.chapters.lastOrNull { it.index < bookState.index && !it.hidden }
    }
    val waitingForSpeaker = if (bookState.casting) {
        val cast by vm.cast.state.collectAsStateWithLifecycle()
        CastDevicePill(cast, "book-cast-status", onCast)
        cast.waitingForDirectStart
    } else false

    BookSeekSection(vm, bookState)
    if (!compact) Spacer(Modifier.height(WildStringSpacing.related))
    BookPlayerActions(
        bookState = bookState,
        onSpeed = vm.bookPlayback::setSpeed,
        onSeriesAutoplay = vm.bookPlayback::setSeriesAutoplay,
        onOpenChapters = onOpenChapters,
    )
    if (!compact) Spacer(Modifier.height(WildStringSpacing.related))

    val playbackState = stringResource(when {
        bookState.loading || bookState.buffering || waitingForSpeaker -> R.string.playback_buffering
        bookState.playing -> R.string.playback_playing
        else -> R.string.playback_paused
    })
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = tactile { previousChapter?.let { vm.bookPlayback.selectChapter(it.index, bookState.playing) } },
            enabled = previousChapter != null && !bookState.loading,
            modifier = Modifier.size(48.dp).testTag("book-audio-prev"),
        ) {
            Icon(Icons.Default.SkipPrevious, stringResource(R.string.books_prev_chapter), Modifier.size(28.dp))
        }
        PlaybackSkipButton(
            rewind = true,
            onClick = tactile { vm.bookPlayback.seekBy(-15_000L) },
            modifier = Modifier.testTag("book-audio-rewind"),
            enabled = activeChapter != null && !bookState.loading && bookState.canSeek,
        )
        FilledIconButton(
            onClick = tactile(vm.bookPlayback::togglePlay),
            enabled = !bookState.loading && !waitingForSpeaker,
            colors = playbackButtonColors(),
            modifier = Modifier.size(if (compact) 52.dp else 64.dp).testTag("book-audio-play-toggle").semantics { stateDescription = playbackState },
        ) {
            val motionAllowed = LocalWaveformMotion.current && playbackMotionAllowed()
            Box(contentAlignment = Alignment.Center) {
                if (bookState.loading || waitingForSpeaker || delayed(bookState.buffering, 300)) {
                    val spinnerMod = Modifier.size(48.dp)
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
                    Icon(
                        if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        if (playing) stringResource(R.string.pause) else stringResource(R.string.play),
                        Modifier.size(34.dp).offset(x = if (playing) 0.dp else 1.dp),
                    )
                }
                if (!motionAllowed) {
                    playPauseIcon(bookState.playing)
                } else {
                    Crossfade(bookState.playing, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(), label = "book-play-pause", content = playPauseIcon)
                }
            }
        }
        PlaybackSkipButton(
            rewind = false,
            onClick = tactile { vm.bookPlayback.seekBy(30_000L) },
            modifier = Modifier.testTag("book-audio-forward"),
            enabled = activeChapter != null && !bookState.loading && bookState.canSeek,
        )
        IconButton(
            onClick = tactile { vm.bookPlayback.nextChapter() },
            modifier = Modifier.size(48.dp).testTag("book-audio-next"),
            enabled = bookState.chapters.isNotEmpty() && bookState.index < bookState.chapters.lastIndex && !bookState.loading,
        ) {
            Icon(Icons.Default.SkipNext, stringResource(R.string.books_next_chapter), Modifier.size(28.dp))
        }
    }

    if (bookState.beforeAlignment != null) {
        TextButton(onClick = vm.bookPlayback::returnFromAlignment, modifier = Modifier.testTag("book-playback-return")) {
            Text(stringResource(R.string.books_align_return))
        }
    }
    if (bookState.syncConflict) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp)
                .testTag("book-audio-sync-conflict"),
            shape = WildStringShapes.card,
            color = MaterialTheme.colorScheme.errorContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.books_audio_sync_conflict),
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(
                    onClick = { vm.bookPlayback.reloadFromServer() },
                    modifier = Modifier.testTag("book-audio-sync-reload"),
                ) {
                    Text(stringResource(R.string.books_resume_from_server))
                }
            }
        }
    } else if (bookState.error != null) {
        Text(
            bookState.error,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun BookSeekSection(vm: MusicViewModel, bookState: BookPlaybackState) {
    val feedback = LocalTactileFeedback.current
    val positionMs by vm.bookPlayback.positionMs.collectAsStateWithLifecycle()
    val durationMs = bookState.durationMs.takeIf { it > 0L } ?: bookState.activeChapter?.resolvedDurationMs ?: 0L
    var scrubMs by remember(bookState.book?.id, bookState.index) { mutableStateOf<Float?>(null) }
    val remaining = remember(bookState.chapters, bookState.index) {
        bookState.chapters.audioTimeRemaining(bookState.index)
    }
    val timeline = remember(bookState.chapters) { BookTimeline(bookState.chapters) }
    var whole by rememberSaveable { mutableStateOf(false) }
    val showBook = whole && timeline.available && bookState.activeChapter?.hidden == false
    val duration = if (showBook) timeline.total else durationMs
    val actual = if (showBook) timeline.elapsed(bookState.index, positionMs) else positionMs
    val displayPos = scrubMs?.toLong() ?: actual
    Column(Modifier.fillMaxWidth()) {
        val maxRange = duration.coerceAtLeast(0L).toFloat()
        PlaybackSlider(
            value = (scrubMs ?: actual.toFloat()).coerceIn(0f, maxRange),
            onValueChange = { scrubMs = it },
            onValueChangeFinished = {
                scrubMs?.let {
                    feedback(TactileKind.Tap)
                    if (showBook) {
                        val (index, position) = timeline.locate(it.toLong())
                        if (index != bookState.index) vm.bookPlayback.selectChapter(index, bookState.playing, position)
                        else vm.bookPlayback.seekTo(position)
                    } else vm.bookPlayback.seekTo(it.toLong())
                }
                scrubMs = null
            },
            valueRange = 0f..maxRange,
            enabled = durationMs > 0L && !bookState.loading && bookState.canSeek,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                formatTime(displayPos),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (timeline.available && bookState.activeChapter?.hidden == false) {
                TextButton({ whole = !whole; scrubMs = null }, Modifier.padding(start = 6.dp).testTag("book-seek-mode"),
                    contentPadding = PaddingValues(horizontal = 6.dp)) {
                    Text(stringResource(if (showBook) R.string.book_whole else R.string.book_current))
                    Icon(Icons.Default.SwapHoriz, null, Modifier.size(18.dp))
                }
            }
            if (bookState.activeChapter != null && remaining.followingMs != null) {
                Box(Modifier.weight(1f).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                    BookAudioRemaining(if (showBook) (duration-displayPos).coerceAtLeast(0) else remaining.at(displayPos))
                }
            }
            Text(
                formatTime(duration),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun BookPlayerActions(
    bookState: BookPlaybackState,
    onSpeed: (Float) -> Unit,
    onSeriesAutoplay: (Boolean) -> Unit,
    onOpenChapters: (() -> Unit)?,
) {
    val context = LocalContext.current
    var speedMenuOpen by remember(bookState.casting) { mutableStateOf(false) }
    val speed = if (bookState.casting) "1×" else bookState.speed.toString().removeSuffix(".0") + "×"
    val series = stringResource(R.string.books_series_autoplay)
    val chapters = stringResource(R.string.books_chapters)
    val style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val gap = 8.dp
    val padding = PaddingValues(0.dp)
    val iconSize = 18.dp
    val iconGap = 4.dp
    val iconSpace = iconSize + iconGap
    fun buttonWidth(label: String) = with(density) {
        measurer.measure(label, style, maxLines = 1, softWrap = false).size.width.toDp() + 20.dp
    }

    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // Match the two side buttons so the series switch stays below Play. Keep the rate readable first.
        val speedWidth = buttonWidth("${BOOK_PLAYBACK_RATES.maxBy { it.toString().length }}×").coerceAtLeast(48.dp)
        val seriesWidth = buttonWidth(series) + iconSpace
        val sideSpace = (maxWidth - seriesWidth) / (if (onOpenChapters == null) 1 else 2) - gap
        val labelWidth = if (onOpenChapters == null) speedWidth else maxOf(speedWidth, buttonWidth(chapters))
        val showSeries = sideSpace >= speedWidth
        val showChaptersLabel = sideSpace >= labelWidth
        val showSideIcons = sideSpace >= labelWidth + iconSpace
        val sideWidth = when {
            showSideIcons -> labelWidth + iconSpace
            showChaptersLabel -> labelWidth
            else -> speedWidth
        }
        Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
            Box {
                OutlinedButton(
                    onClick = {
                        if (bookState.casting) android.widget.Toast.makeText(context, R.string.cast_fixed_speed, android.widget.Toast.LENGTH_SHORT).show()
                        else speedMenuOpen = true
                    },
                    shape = MaterialTheme.shapes.small,
                    contentPadding = padding,
                    modifier = Modifier.width(sideWidth).heightIn(min = 48.dp).alpha(if (bookState.casting) 0.68f else 1f).testTag("book-audio-speed"),
                ) {
                    if (showSideIcons) {
                        Icon(Icons.Default.Speed, null, Modifier.size(iconSize))
                        Spacer(Modifier.width(iconGap))
                    }
                    Text(speed, style = style, maxLines = 1)
                }
                DropdownMenu(expanded = speedMenuOpen, onDismissRequest = { speedMenuOpen = false }) {
                    BOOK_PLAYBACK_RATES.forEach { rate ->
                        DropdownMenuItem(
                            text = { Text("${rate}×", style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum")) },
                            trailingIcon = if (kotlin.math.abs(bookState.speed - rate) < 0.01f) {
                                { Icon(Icons.Default.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary) }
                            } else null,
                            onClick = tactile(TactileKind.Select) {
                                speedMenuOpen = false
                                onSpeed(rate)
                            },
                        )
                    }
                }
            }
            OutlinedButton(
                onClick = tactile(if (bookState.seriesAutoplay) TactileKind.ToggleOff else TactileKind.ToggleOn) {
                    onSeriesAutoplay(!bookState.seriesAutoplay)
                },
                shape = MaterialTheme.shapes.small,
                contentPadding = padding,
                colors = if (bookState.seriesAutoplay) {
                    ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                } else {
                    ButtonDefaults.outlinedButtonColors()
                },
                border = BorderStroke(
                    1.dp,
                    if (bookState.seriesAutoplay) MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
                    else MaterialTheme.colorScheme.outlineVariant,
                ),
                modifier = Modifier
                    .width(if (showSeries) seriesWidth else 48.dp)
                    .heightIn(min = 48.dp)
                    .focusProperties { canFocus = false }
                    .semantics { selected = bookState.seriesAutoplay }
                    .testTag("book-series-autoplay-toggle"),
            ) {
                Icon(
                    if (showSeries && bookState.seriesAutoplay) Icons.Default.Check else Icons.Default.Repeat,
                    contentDescription = if (showSeries) null else series,
                    modifier = Modifier.size(iconSize),
                )
                if (showSeries) {
                    Spacer(Modifier.width(iconGap))
                    Text(series, style = style, maxLines = 1)
                }
            }
            if (onOpenChapters != null) {
                OutlinedButton(
                    onClick = tactile(onOpenChapters),
                    shape = MaterialTheme.shapes.small,
                    contentPadding = padding,
                    modifier = Modifier.width(sideWidth).heightIn(min = 48.dp).testTag("book-player-chapters-open"),
                ) {
                    if (!showChaptersLabel || showSideIcons) {
                        Icon(Icons.AutoMirrored.Filled.QueueMusic, if (showChaptersLabel) null else chapters, Modifier.size(iconSize))
                        if (showChaptersLabel) Spacer(Modifier.width(iconGap))
                    }
                    if (showChaptersLabel) Text(chapters, style = style, maxLines = 1)
                }
            }
        }
    }
}

@Composable
internal fun BookAudioRemaining(remainingMs: Long) {
    Text(
        stringResource(R.string.books_listening_time_remaining, formatTime(remainingMs)),
        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private val BookTabStyle = TextStyle(
    fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center,
)

@Composable
internal fun BookTabs(labels: List<String>, tab: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val highlight = if (LocalDarkAppearance.current) colors.onSurface.copy(alpha = .14f) else colors.surface
    val segmentWidth = 88.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(modifier.width(segmentWidth * labels.size)) {
        // Allow for the segment padding and rounding across equal-width cells.
        val labelSpace = maxWidth / labels.size - 16.dp
        val measurer = rememberTextMeasurer()
        val style = with(LocalDensity.current) {
            val longest = labels.maxOf { measurer.measure(it, BookTabStyle, softWrap = false).size.width }
            if (longest <= labelSpace.toPx()) BookTabStyle else {
                val scale = (labelSpace.toPx() / longest).coerceAtLeast(.6f)
                BookTabStyle.copy(fontSize = (BookTabStyle.fontSize.toPx() * scale).toSp())
            }
        }
        Spacer(Modifier.matchParentSize().padding(vertical = 4.dp)
            .background(colors.onSurface.copy(alpha = .08f), WildStringShapes.pill))
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).height(IntrinsicSize.Min).selectableGroup()) {
            labels.forEachIndexed { i, label ->
                val active = tab == i
                Box(
                    Modifier.weight(1f).fillMaxHeight().clip(WildStringShapes.pill)
                        .selectable(active, role = Role.Tab) { onSelect(i) }
                        .testTag("book-tab-$i")
                        .padding(horizontal = 3.dp, vertical = 7.dp)
                        .background(if (active) highlight else Color.Transparent, WildStringShapes.pill)
                        .padding(horizontal = 3.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, Modifier.fillMaxWidth(), style = style,
                        color = if (active) colors.onPrimaryContainer else colors.onSurface.copy(alpha = .76f))
                }
            }
        }
    }
}

@Composable
private fun BookReadingPane(
    vm: MusicViewModel, state: BookPlaybackState, tab: Int, modifier: Modifier, onTranscript: () -> Unit,
) {
    val book = state.book ?: return
    key(book.id, state.index, tab) {
        Column(modifier) {
            if (state.activeChapter?.hidden == true) Text(stringResource(R.string.book_hidden))
            else if (tab == 1) ChapterTranscript(vm, book.id, state)
            else ListeningRecap(vm, book.id, state, onTranscript)
        }
    }
}

private const val CHAPTER_SEARCH_MIN = 20

@Composable
internal fun ChapterSearchButton(count: Int, search: MutableState<TextFieldState?>) {
    if (count < CHAPTER_SEARCH_MIN) return
    val open = search.value != null
    IconButton(onClick = { search.value = if (open) null else TextFieldState() }) {
        Icon(if (open) Icons.Default.Close else Icons.Default.Search,
            stringResource(if (open) R.string.books_close_search else R.string.books_search_chapters))
    }
}

@Composable
private fun BookPlayerChapters(vm: MusicViewModel, bookState: BookPlaybackState, search: MutableState<TextFieldState?>,
    modifier: Modifier, onSelected: () -> Unit) {
    val book = bookState.book ?: return
    val visits = rememberChapterVisits(vm, book.id, audio = true)
    val position = vm.bookPlayback.positionMs.collectAsStateWithLifecycle()
    BookPlayerChapterList(
        chapters = bookState.chapters,
        search = search,
        activeIndex = bookState.index,
        playing = bookState.playing,
        modifier = modifier.testTag("book-player-chapter-list"),
        visits = visits,
        positionMs = { position.value },
        onSelect = { index ->
            val resume = if (index == bookState.index) position.value
                else visits?.entries?.get(index)?.takeUnless { it.completed }?.positionMs ?: 0L
            vm.bookPlayback.selectChapter(index, true, resume)
            onSelected()
        },
    )
}

@Composable
internal fun BookPlayerChapterList(
    chapters: List<BookAudioChapter>,
    search: MutableState<TextFieldState?>,
    activeIndex: Int,
    playing: Boolean,
    modifier: Modifier = Modifier,
    visits: ChapterVisits? = null,
    positionMs: () -> Long = { 0L },
    onEdit: ((BookAudioChapter) -> Unit)? = null,
    onSelect: (Int) -> Unit,
) {
    val listState = rememberLazyListState()
    val focus = LocalFocusManager.current
    var section by remember { mutableStateOf<String?>(null) }
    // Null means collapsed. Opening an empty search must not reset the scroll position.
    val field = search.value
    val query = field?.committedQuery().orEmpty()
    var showHidden by remember { mutableStateOf(false) }
    var locate by remember { mutableIntStateOf(0) }
    val groups = remember(chapters) { chapters.audioSections() }
    val hidden = remember(chapters) { chapters.count { it.hidden } }
    val visible = remember(chapters, section, groups, query, showHidden) {
        chapters.filterAudioChapters(query, section?.takeIf { choice -> groups.any { it.orEmpty() == choice } }, showHidden)
    }
    val numberStyle = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")
    val numberWidth = chapterNumberWidth((chapters.lastOrNull()?.index ?: 0) + 1, numberStyle)
    LaunchedEffect(query, section, showHidden, locate) {
        if (visible.isNotEmpty()) {
            val row = if (locate > 0 && field == null) visible.indexOfFirst { it.index == activeIndex } else 0
            listState.scrollToItem(row.coerceAtLeast(0))
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (field != null) {
            val requester = remember { FocusRequester() }
            BackHandler { search.value = null }
            LaunchedEffect(Unit) { requester.requestFocus() }
            OutlinedTextField(
                state = field,
                lineLimits = TextFieldLineLimits.SingleLine,
                placeholder = { Text(stringResource(R.string.books_search_chapters)) },
                leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) },
                trailingIcon = if (field.text.isNotEmpty()) {
                    {
                        IconButton(onClick = { field.clearText(); locate = 0 }) {
                            Icon(Icons.Default.Close, stringResource(R.string.clear_search), Modifier.size(18.dp))
                        }
                    }
                } else null,
                shape = WildStringShapes.control,
                colors = searchFieldColors(border = MaterialTheme.colorScheme.outlineVariant),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = { focus.clearFocus() },
                modifier = Modifier.fillMaxWidth().focusRequester(requester),
            )
        }
        if (groups.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = section == null,
                    onClick = {
                        focus.clearFocus()
                        section = null
                        locate = 0
                    },
                    label = { Text(stringResource(R.string.books_all_chapter_sections)) },
                    shape = MaterialTheme.shapes.small,
                )
                groups.forEach { group ->
                    FilterChip(
                        selected = section == group.orEmpty(),
                        onClick = {
                            focus.clearFocus()
                            section = group.orEmpty()
                            locate = 0
                        },
                        label = { Text(group ?: stringResource(R.string.books_ungrouped_chapters), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.widthIn(max = 220.dp),
                    )
                }
            }
        }
        if (chapters.size >= CHAPTER_SEARCH_MIN || hidden > 0) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chapters.size >= CHAPTER_SEARCH_MIN) {
                    TextButton(
                        enabled = activeIndex >= 0,
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = tactile(TactileKind.Select) {
                            focus.clearFocus()
                            search.value = null
                            section = null
                            if (chapters.firstOrNull { it.index == activeIndex }?.hidden == true) showHidden = true
                            locate++
                        },
                    ) { Text(stringResource(R.string.books_locate_chapter)) }
                }
                if (hidden > 0) {
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = tactile(if (showHidden) TactileKind.ToggleOff else TactileKind.ToggleOn) {
                            showHidden = !showHidden
                            locate = 0
                        },
                    ) {
                        Text(stringResource(if (showHidden) R.string.books_hide_hidden_chapters else R.string.books_show_hidden_chapters, hidden),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
                    }
                }
            }
        }
        if (visible.isEmpty()) {
            Text(stringResource(R.string.books_no_matching_chapters), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(visible, key = { it.index }) { chapter ->
                val current = chapter.index == activeIndex
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(WildStringShapes.row)
                        .background(if (current) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent)
                        .semantics { selected = current }
                        .clickable(onClick = tactile(TactileKind.Select) {
                            focus.clearFocus()
                            onSelect(chapter.index)
                        })
                        .padding(start = 12.dp, end = if (onEdit == null) 12.dp else 0.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.width(numberWidth), contentAlignment = Alignment.Center) {
                        if (current && playing) {
                            Icon(
                                Icons.Default.GraphicEq,
                                null,
                                Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        } else {
                            Text(
                                "%02d".format(chapter.index + 1),
                                style = numberStyle,
                                color = if (current) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    val visit = visits?.entries?.get(chapter.index)
                    val duration = chapter.resolvedDurationMs
                    val position = if (current) positionMs() else visit?.positionMs ?: 0L
                    val partial = position > 0L && position < duration && (current || visit?.completed != true)
                    val label = when {
                        partial -> stringResource(R.string.chapter_listened, formatTime(position), formatTime(duration))
                        visit?.completed == true || (duration > 0 && position >= duration) -> stringResource(R.string.chapter_finished_listening)
                        current || visit != null -> stringResource(R.string.chapter_opened)
                        visits == null -> null
                        visits.incompleteHistory -> stringResource(R.string.chapter_unknown)
                        else -> stringResource(R.string.chapter_unheard)
                    }
                    val secondary = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
                    Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            chapter.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (label != null) {
                            Text(label, style = secondary, color = if (current) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (partial) {
                            LinearProgressIndicator(
                                progress = { position.toFloat() / duration },
                                modifier = Modifier.fillMaxWidth(),
                                trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f),
                                drawStopIndicator = {},
                            )
                        }
                    }
                    if (!partial) {
                        Text(formatTime(duration), style = secondary, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (onEdit != null) {
                        var expanded by remember { mutableStateOf(false) }
                        Box {
                            IconButton(
                                onClick = {
                                    focus.clearFocus()
                                    expanded = true
                                },
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    stringResource(R.string.books_chapter_actions, chapter.title),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.books_edit_chapter)) },
                                    leadingIcon = { Icon(Icons.Default.Edit, null) },
                                    onClick = {
                                        expanded = false
                                        onEdit(chapter)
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

@Composable
internal fun chapterNumberWidth(largestNumber: Int, style: TextStyle): Dp {
    val measurer = rememberTextMeasurer()
    val digits = "0".repeat(largestNumber.toString().length.coerceAtLeast(2))
    val widthPx = measurer.measure(digits, style, maxLines = 1, softWrap = false).size.width
    return with(LocalDensity.current) { widthPx.toDp().coerceAtLeast(28.dp) }
}
