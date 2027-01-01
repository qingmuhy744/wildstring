package com.wildstring.app.ui

import com.wildstring.app.ui.designsystem.WildStringType
import com.wildstring.app.ui.designsystem.WildProgressBar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.WildStringShapes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import retrofit2.HttpException

private fun Submission.statusLabel() = when (status) {
    "conflict" -> R.string.sharing_needs_resolution
    "returned" -> R.string.sharing_returned
    "published" -> R.string.sharing_published
    "withdrawn" -> R.string.sharing_withdrawn
    else -> if (canReview) R.string.sharing_for_review else R.string.sharing_pending
}

@Composable
internal fun SubmissionDialog(
    vm: MusicViewModel, state: SharingState, initial: String, retry: () -> Unit, close: () -> Unit,
) {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    val items = state.data?.submissions.orEmpty()
    var selected by rememberSaveable(owner, initial) { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val list = rememberLazyListState()
    val leave = {
        if (!busy) {
            if (selected.isNotEmpty() && initial.isEmpty()) selected = "" else close()
        }
    }
    Dialog(onDismissRequest = leave, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.secondaryWindow(1040.dp).testTag("submission-dialog"), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                val split = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad && maxWidth >= 760.dp && items.isNotEmpty()
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(if (split) close else leave, enabled = !busy) {
                            if (split) Icon(Icons.Default.Close, stringResource(R.string.close))
                            else Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                        }
                        Text(stringResource(R.string.sharing_submissions), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        if (selected.isEmpty() || split) IconButton({ reload++; retry() }, enabled = !busy) {
                            Icon(Icons.Default.Refresh, stringResource(R.string.agent_ws_refresh_notifications))
                        }
                    }
                    Row(Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (split || selected.isEmpty()) {
                            LazyColumn(
                                if (split) Modifier.width(280.dp) else Modifier.fillMaxWidth(),
                                state = list,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (state.error != null) item { ErrorMessage(state.error, retry) }
                                else if (state.data == null) item { WildProgressBar() }
                                else if (items.isEmpty()) item { Text(stringResource(R.string.sharing_none), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                items(items, key = { it.id }) { item ->
                                    Surface(
                                        shape = MaterialTheme.shapes.large,
                                        color = if (selected == item.id) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                        modifier = Modifier.fillMaxWidth().testTag("submission-${item.id}").clickable(enabled = !busy) { selected = item.id },
                                    ) {
                                        ListItem(
                                            headlineContent = { Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                            supportingContent = {
                                                Text(stringResource(R.string.sharing_item, item.libraryName, stringResource(item.statusLabel())))
                                            },
                                            colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                                        )
                                    }
                                }
                            }
                        }
                        if (selected.isNotEmpty()) key(owner, selected, reload) {
                            SubmissionDetail(vm, owner, selected, busy, { busy = it }) {
                                retry()
                                if (initial.isNotEmpty()) close() else selected = ""
                            }
                        } else if (split) Text(stringResource(R.string.sharing_pick), Modifier.padding(top = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun SubmissionDetail(
    vm: MusicViewModel, owner: RequestOwner, id: String, busy: Boolean, setBusy: (Boolean) -> Unit, done: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var request by remember { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf<Submission?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(id, request) {
        detail = null
        failure = null
        try {
            detail = vm.repository.api().submission(id, owner)
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            failure = friendlyError(cause)
        }
    }
    val item = detail
    if (item == null) {
        failure?.let { ErrorMessage(it) { request++ } } ?: WildProgressBar()
        return
    }

    var mode by rememberSaveable(item.version) { mutableStateOf("") }
    var reason by rememberSaveable(item.version) { mutableStateOf("") }
    var title by rememberSaveable(item.version) { mutableStateOf(item.title) }
    val pad = LocalAndroidLayoutMode.current == AndroidLayoutMode.Pad
    val review = item.canReview && item.status == "pending"
    val canResolve = pad && item.canResolve
    val submitting = item.canResubmit || canResolve
    fun decide(action: String) {
        if (busy) return
        val body = jsonBody("version" to item.version).apply {
            when (action) {
                "return" -> addProperty("reason", reason.trim())
                "edit", "resubmit", "resolve" -> addProperty("title", title.trim())
            }
        }
        setBusy(true)
        failure = null
        scope.launch {
            try {
                vm.repository.api().decideSubmission(id, action, body, owner)
                if (owner.profile != vm.repository.session.cacheScope()) return@launch
                if (action == "approve" || action == "resolve" || action == "resubmit") {
                    when (item.kind) {
                        "music" -> vm.refreshLibraries(recheck = true)
                        "book" -> vm.refreshShelf()
                        "podcast" -> vm.podcastBrowser.reloadList()
                    }
                }
                done()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                failure = friendlyError(cause)
                if (cause is HttpException && cause.code() in setOf(401, 403, 404, 409)) detail = null
            } finally {
                setBusy(false)
            }
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(Modifier.weight(1f, fill = false).fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp).testTag("submission-content"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(item.title, style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.sharing_item, item.libraryName, stringResource(item.statusLabel())),
                    fontWeight = FontWeight.Medium)
                Text(stringResource(R.string.sharing_by, item.submitter, item.version),
                    style = WildStringType.numeric(MaterialTheme.typography.bodyMedium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                item.reason?.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                if (item.status == "conflict" && !canResolve) Text(stringResource(R.string.sharing_conflict_help), color = MaterialTheme.colorScheme.onSurfaceVariant)
                listOfNotNull(item.author, item.filename, item.sourceUrl, item.description).filter(String::isNotBlank).forEach {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
                if (!item.previewUrl.isNullOrBlank()) SubmissionPreview(vm.repository, item, owner)
                if (item.canWithdraw) OutlinedButton(
                    { mode = "withdraw" },
                    enabled = !busy,
                    shape = WildStringShapes.control,
                    colors = destructiveOutlinedColors(),
                    border = destructiveOutlinedBorder(),
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Text(stringResource(R.string.sharing_withdraw))
                }
            }
        }
        if (busy) WildProgressBar()
        failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (review) {
                Button({ decide("approve") }, Modifier.testTag("submission-approve"), shape = WildStringShapes.control, enabled = !busy) {
                    Text(stringResource(R.string.sharing_approve))
                }
                OutlinedButton({ mode = "return" }, Modifier.testTag("submission-return"), shape = WildStringShapes.control, enabled = !busy) {
                    Text(stringResource(R.string.sharing_return))
                }
            }
            if (item.canEdit || submitting) OutlinedButton({
                mode = when {
                    canResolve -> "resolve"
                    item.canResubmit -> "resubmit"
                    else -> "edit"
                }
            }, shape = WildStringShapes.control, enabled = !busy) {
                Text(stringResource(when {
                    canResolve -> R.string.sharing_resolve
                    item.canResubmit -> R.string.sharing_resubmit
                    else -> R.string.sharing_edit
                }))
            }
        }
    }
    val allowed = when (mode) {
        "resolve" -> canResolve
        "edit" -> item.canEdit
        "resubmit" -> item.canResubmit
        "return" -> review
        "withdraw" -> item.canWithdraw
        else -> false
    }
    if (allowed) {
        val returning = mode == "return"
        val withdrawing = mode == "withdraw"
        val label = when (mode) {
            "return" -> R.string.sharing_return
            "withdraw" -> R.string.sharing_withdraw
            "resolve" -> R.string.sharing_resolve
            "resubmit" -> R.string.sharing_resubmit
            else -> R.string.sharing_edit
        }
        AlertDialog(
            onDismissRequest = { if (!busy) mode = "" },
            title = { Text(stringResource(label)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(item.title)
                    if (!withdrawing) OutlinedTextField(
                        value = if (returning) reason else title,
                        onValueChange = { if (returning) reason = it else title = it },
                        enabled = !busy, singleLine = !returning, maxLines = if (returning) 4 else 1,
                        modifier = Modifier.testTag("submission-input"),
                        label = { Text(stringResource(if (returning) R.string.sharing_reason else R.string.sharing_title)) },
                    )
                    failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton({ decide(mode) }, Modifier.testTag("submission-confirm"), destructive = withdrawing,
                    enabled = !busy && when {
                        returning -> reason.isNotBlank()
                        withdrawing -> true
                        else -> title.isNotBlank() && (mode != "edit" || title.trim() != item.title)
                    }) { Text(stringResource(label)) }
            },
            dismissButton = { TextButton({ mode = "" }, enabled = !busy) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
