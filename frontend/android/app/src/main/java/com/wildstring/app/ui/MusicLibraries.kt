package com.wildstring.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.saveable.rememberSaveable
import com.wildstring.app.AppLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.launch
import com.wildstring.app.ui.designsystem.FilterPill
import com.wildstring.app.ui.designsystem.WildStringShapes

private val sections = linkedMapOf("music" to R.string.nav_music, "book" to R.string.nav_books, "podcast" to R.string.nav_podcast)

@Composable
private fun SpaceCover(vm: MusicViewModel, space: SharingSpace, modifier: Modifier) {
    val url = space.coverUrl?.takeIf { it.startsWith("/api/v1/") }?.let {
        vm.repository.requireEndpoint().resolve(it.drop(1))?.toString()
    }
    LibraryArtwork(vm, space.kind, url, modifier)
}

@Composable
internal fun LibraryArtwork(vm: MusicViewModel, kind: String, url: String?, modifier: Modifier) {
    val icon = when (kind) {
        "music" -> Icons.Default.LibraryMusic
        "book" -> Icons.Default.Book
        else -> Icons.Default.Podcasts
    }
    Box(modifier.clip(WildStringShapes.cover).background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center) {
        Icon(icon, stringResource(sections.getValue(kind)), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (url != null) {
            val key = "${vm.repository.session.cacheScope()}:$url"
            val model = ImageRequest.Builder(LocalContext.current).data(url).memoryCacheKey(key).diskCacheKey(key).build()
            AsyncImage(model, null, imageLoader = vm.imageLoader, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
internal fun SongLibraryFilter(libraries: List<MusicLibrary>, library: MusicLibrary?, chipWidth: Dp, select: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton({ expanded = true }, Modifier.testTag("music-library-filter")) {
            Icon(Icons.Default.FilterList, stringResource(R.string.music_filter_library),
                tint = if (library != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded, { expanded = false }) {
            val options = listOf(null to stringResource(R.string.music_all_libraries)) + libraries.map { it.id to it.name }
            for ((id, label) in options) {
                val active = id == library?.id
                DropdownMenuItem(
                    text = { Text(label) },
                    trailingIcon = { if (active) Icon(Icons.Default.Check, null) },
                    modifier = Modifier.testTag("music-library-${id ?: "all"}").semantics { selected = active },
                    onClick = { expanded = false; select(id) },
                )
            }
        }
    }
    if (library != null) {
        FilterPill(
            library.name, active = true, click = { select(null) },
            modifier = Modifier.widthIn(max = chipWidth).padding(end = 8.dp).testTag("music-clear-library"),
            trailing = Icons.Default.Close, trailingDescription = stringResource(R.string.track_info_clear_filter),
        )
    }
}

@Composable
internal fun ContentDisplay(vm: MusicViewModel, state: MusicState) {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    val action = remember(owner) { FeatureAction() }
    val scope = rememberCoroutineScope()
    var members by remember(owner) { mutableStateOf<SharingSpace?>(null) }
    var trash by remember(owner) { mutableStateOf<SharingSpace?>(null) }
    val sharing = state.sharing
    LaunchedEffect(owner) { vm.refreshSharing() }
    when {
        sharing.error != null -> ErrorMessage(sharing.error) { vm.refreshSharing() }
        sharing.data == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        sharing.data.spaces.isEmpty() -> Text(stringResource(R.string.no_memberships))
        else -> {
            if (action.message != DONE_STATUS) ActionStatus(action)
            for ((kind, label) in sections) {
                val spaces = sharing.data.spaces.filter { it.kind == kind }
                if (spaces.isEmpty()) continue
                SettingsGroup(stringResource(label)) {
                    for (space in spaces) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).heightIn(min = 64.dp).testTag("display-$kind-${space.id}")
                                .toggleable(space.displayed, !action.busy, Role.Switch) { visible ->
                                    scope.launch {
                                        action.run {
                                            vm.repository.api().setDisplay(kind, space.id, jsonBody("displayed" to visible), owner)
                                            vm.refreshLibraries().join()
                                            if (kind == "book") vm.refreshShelf()
                                        }
                                    }
                                }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                SpaceCover(vm, space, Modifier.size(40.dp))
                                Text(space.name, Modifier.weight(1f))
                                Switch(space.displayed, null, enabled = !action.busy)
                            }
                            if (space.role == LibraryRole.Manager) {
                                var open by remember(space.id) { mutableStateOf(false) }
                                Box {
                                    IconButton({ open = true }, Modifier.testTag("space-options-${space.id}")) {
                                        Icon(Icons.Default.MoreVert, stringResource(R.string.pod_scr_more_options))
                                    }
                                    DropdownMenu(open, { open = false }) {
                                        DropdownMenuItem(text = { Text(stringResource(R.string.add_permission)) },
                                            onClick = { open = false; members = space })
                                        if (kind == "book") DropdownMenuItem(text = { Text(stringResource(R.string.sharing_trash)) },
                                            onClick = { open = false; trash = space })
                                    }
                                }
                            } else if (sharing.data.spaces.any { it.role == LibraryRole.Manager }) {
                                Spacer(Modifier.width(48.dp))
                            }
                        }
                    }
                }
            }
        }
    }
    members?.let { AddPermissionDialog(vm, it) { members = null } }
    trash?.let { BookTrashDialog(vm.repository, it, vm::refreshShelf) { trash = null } }
}

@Composable
private fun AddPermissionDialog(vm: MusicViewModel, space: SharingSpace, close: () -> Unit) {
    val owner = RequestOwner(vm.repository.session.cacheScope())
    val scope = rememberCoroutineScope()
    val action = remember { FeatureAction() }
    var members by remember { mutableStateOf<List<LibraryMember>?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        action.run {
            members = vm.repository.api().libraryMembers(space.kind, space.id, owner).members
                .filter { it.role == LibraryRole.Viewer || it.role == LibraryRole.Contributor }
        }
    }
    AlertDialog(onDismissRequest = { if (!action.busy) close() },
        title = { Text(stringResource(R.string.add_permission)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(space.name, style = MaterialTheme.typography.titleMedium)
                if (action.message != DONE_STATUS) ActionStatus(action)
                if (members == null && !action.busy) TextButton({ attempt++ }) { Text(stringResource(R.string.retry)) }
                if (members?.isEmpty() == true) Text(stringResource(R.string.no_add_members))
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(members.orEmpty(), key = { it.id }) { user ->
                        val checked = user.role == LibraryRole.Contributor
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("member-${user.id}")
                            .toggleable(checked, !action.busy, Role.Switch) { allowed ->
                                scope.launch {
                                    action.run {
                                        val role = if (allowed) LibraryRole.Contributor else LibraryRole.Viewer
                                        vm.repository.api().changeMember(space.kind, space.id, user.id, jsonBody("role" to role.name.lowercase()), owner)
                                        members = members?.map { if (it.id == user.id) it.copy(role = role) else it }
                                    }
                                }
                            }, verticalAlignment = Alignment.CenterVertically) {
                            Text(user.username, Modifier.weight(1f))
                            Switch(checked, null, enabled = !action.busy)
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(close, enabled = !action.busy) { Text(stringResource(R.string.close)) } })
}

@Composable
internal fun MusicUpload(vm: MusicViewModel, state: MusicState) {
    val targets = state.sharing.data?.spaces.orEmpty().filter {
        it.kind == "music" && it.acceptsUpload(state.account?.isOwner == true)
    }
    if (targets.isEmpty()) return
    val context = LocalContext.current
    val owner = RequestOwner(vm.repository.session.cacheScope())
    val action = remember(owner) { FeatureAction() }
    val scope = rememberCoroutineScope()
    var choose by rememberSaveable(owner) { mutableStateOf(false) }
    var destination by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    val select = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val library = destination
        destination = null
        if (uri != null && library != null) scope.launch {
            action.run {
                val part = withContext(Dispatchers.IO) {
                    context.buildMultipartFromUri(uri, "audio") { context.contentResolver.getType(uri) ?: "application/octet-stream" }
                }
                val result = vm.repository.api().uploadMusic(library, part, owner)
                vm.notify(AppLanguage.string(when (result.text("status")) {
                    "pending" -> R.string.sharing_submitted
                    "conflict" -> R.string.sharing_conflict
                    else -> R.string.sharing_published
                }))
                vm.refreshSharing()
                vm.load()
            }
        }
    }
    if (choose) UploadTargetDialog(targets, close = { choose = false }) {
        choose = false
        destination = it.id
        select.launch(arrayOf("audio/*"))
    }
    IconButton({ choose = true }, Modifier.testTag("music-upload"), enabled = !action.busy) {
        if (action.busy) CircularProgressIndicator(Modifier.size(24.dp))
        else Icon(Icons.Default.UploadFile, stringResource(R.string.music_upload))
    }
    LaunchedEffect(action.message) {
        if (!action.busy) action.message?.takeUnless { it == DONE_STATUS }?.let(vm::notify)
    }
}
