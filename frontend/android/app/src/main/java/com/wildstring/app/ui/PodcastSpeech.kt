package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.R
import com.wildstring.app.cast.ActiveCastTarget
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.WildStringShapes
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException

internal fun ActiveCastTarget?.canSeekSpeech() = this !is ActiveCastTarget.Bridge || device.capabilities.canSeek

/** The same query stays mounted when the window changes between a sheet and a side pane. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PodcastSpeechLayout(
    vm: MusicViewModel, scopeId: String?, modifier: Modifier = Modifier,
    content: @Composable (open: (String?, String) -> Unit, side: Boolean) -> Unit,
) {
    val owner = vm.repository.session.cacheScope()
    var name by rememberSaveable(owner, scopeId) { mutableStateOf<String?>(null) }
    var person by rememberSaveable(owner, scopeId) { mutableStateOf<String?>(null) }
    var keyword by rememberSaveable(owner, scopeId) { mutableStateOf("") }
    var submitted by rememberSaveable(owner, scopeId) { mutableStateOf(false) }
    var offset by remember(name, person, keyword) { mutableIntStateOf(0) }
    var hits by remember(name, person, keyword) { mutableStateOf<List<PodcastSpeech>?>(null) }
    var more by remember(name, person, keyword) { mutableStateOf(false) }
    var error by remember(name, person, keyword) { mutableStateOf<String?>(null) }
    var loading by remember(name, person, keyword) { mutableStateOf(false) }
    val size = LocalWindowInfo.current.containerSize
    val width = with(LocalDensity.current) { size.width.toDp() }
    val wide = width >= 840.dp
    val side = wide && name != null
    val close = { name = null; submitted = false }
    val open = { id: String?, label: String ->
        name = label
        person = id
        keyword = ""
        submitted = id != null
    }
    LaunchedEffect(owner, name, person, keyword, submitted, offset) {
        val speaker = name ?: return@LaunchedEffect
        if (!submitted || owner == null) return@LaunchedEffect
        error = null
        loading = true
        try {
            val response = vm.repository.podcastSpeech(person, speaker, keyword, offset)
            hits = if (offset == 0) response.items else hits.orEmpty() + response.items
            more = response.hasMore
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is HttpException && e.code() in listOf(401, 403, 404)) {
                close()
                vm.notify(com.wildstring.app.AppLanguage.string(R.string.pod_speech_forbidden))
            } else {
                error = friendlyError(e)
                submitted = false
            }
        } finally { loading = false }
    }
    val pane: @Composable () -> Unit = {
        val focus = LocalFocusManager.current
        val output by vm.cast.state.collectAsStateWithLifecycle()
        val canSeek = output.activeTarget.canSeekSpeech()
        val search = {
            if (!name.isNullOrBlank()) {
                focus.clearFocus()
                offset = 0
                submitted = true
            }
        }
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("speech-search"),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (person != null) name.orEmpty() else stringResource(R.string.pod_speech_heading),
                    Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton(tactile(close), Modifier.size(48.dp).testTag("speech-close")) {
                    Icon(Icons.Default.Close, stringResource(R.string.close))
                }
            }
            if (person == null) SpeechField(name.orEmpty(), R.string.pod_speech_name, "speech-name", search) {
                name = it.take(80)
                submitted = false
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    SpeechField(keyword, R.string.pod_speech_keyword, "speech-keyword", search) {
                        keyword = it.take(200)
                        submitted = it.isEmpty() && person != null
                    }
                }
                FilledIconButton(tactile(search), enabled = !name.isNullOrBlank() && !loading,
                    modifier = Modifier.size(48.dp).testTag("speech-submit")) {
                    Icon(Icons.Default.Search, stringResource(R.string.pod_speech_search))
                }
            }
            if (!canSeek) Text(stringResource(R.string.pod_speech_no_seek), style = MaterialTheme.typography.bodyMedium)
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("speech-results"), contentPadding = PaddingValues(bottom = 20.dp + if (side) LocalCatalogBottomPadding.current else 0.dp)) {
                items(hits.orEmpty()) { hit ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(hit.episodeTitle, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(hit.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 4, overflow = TextOverflow.Ellipsis)
                        }
                        FilledTonalButton(onClick = tactile {
                            focus.clearFocus()
                            vm.playPodcastSpeech(hit)
                            if (!wide) close()
                        }, enabled = canSeek, modifier = Modifier.widthIn(min = 88.dp).heightIn(min = 48.dp).testTag("speech-play-${hit.episodeId}-${hit.startMs}"),
                            contentPadding = PaddingValues(horizontal = 12.dp)) {
                            Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp))
                            Text(formatTime(hit.startMs), style = WildStringType.numeric(MaterialTheme.typography.labelLarge))
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                item {
                    when {
                        loading -> WildProgressBar(Modifier.padding(vertical = 12.dp))
                        error != null -> {
                            Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { submitted = true }) { Text(stringResource(R.string.retry)) }
                        }
                        submitted && hits?.isEmpty() == true -> Text(stringResource(R.string.pod_speech_empty), Modifier.padding(vertical = 16.dp))
                        more -> TextButton(onClick = { offset = hits.orEmpty().size }) { Text(stringResource(R.string.pod_speech_more)) }
                    }
                }
            }
        }
    }
    Row(modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) { content(open, side) }
        if (side) {
            BackHandler(onBack = close)
            Surface(Modifier.width((width * .34f).coerceIn(336.dp, 424.dp)).fillMaxHeight().imePadding().testTag("speech-side"),
                color = MaterialTheme.colorScheme.surfaceContainerLow, shape = WildStringShapes.panel, content = pane)
        }
    }
    if (name != null && !wide) {
        val sheet = rememberBottomSheetState(
            initialValue = SheetValue.Expanded, enabledValues = setOf(SheetValue.Expanded, SheetValue.Hidden),
        )
        val height = with(LocalDensity.current) { size.height.toDp() }
        ModalBottomSheet(onDismissRequest = close, sheetState = sheet, dragHandle = null,
            properties = systemBarSheetProperties(), containerColor = MaterialTheme.colorScheme.surface) {
            DialogSystemBars()
            Box(Modifier.height((height * .59f).coerceAtLeast(320.dp)).testTag("speech-sheet")) { pane() }
        }
    }
}

@Composable
private fun SpeechField(value: String, hint: Int, tag: String, search: () -> Unit, update: (String) -> Unit) {
    OutlinedTextField(value, update, Modifier.fillMaxWidth().testTag(tag), singleLine = true,
        label = { Text(stringResource(hint)) }, textStyle = MaterialTheme.typography.bodyLarge,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { search() }),
        trailingIcon = if (value.isEmpty()) null else {
            { IconButton(onClick = { update("") }) { Icon(Icons.Default.Close, stringResource(R.string.clear_search)) } }
        },
    )
}
