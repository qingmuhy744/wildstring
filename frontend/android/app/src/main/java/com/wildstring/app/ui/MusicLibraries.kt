package com.wildstring.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import com.wildstring.app.R
import com.wildstring.app.data.MusicLibrary
import com.wildstring.app.data.RequestOwner
import com.wildstring.app.data.friendlyError
import com.wildstring.app.data.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MultipartBody
import retrofit2.HttpException
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable internal fun MusicLibraryChoice(vm: MusicViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    if (!state.librariesSupported) return
    val target = state.libraries.singleOrNull() ?: state.libraries.find { it.id == state.selectedLibraryId }
    val contribute = target?.canAddTrack == true && state.tab == "library" && state.collection == null
    if (state.libraries.size == 1 && !contribute) return
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("music-library-choice"),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        if (state.libraries.isEmpty()) {
            Text(stringResource(R.string.library_no_access), style = MaterialTheme.typography.bodySmall)
        } else if (state.libraries.size > 1) Box(Modifier.weight(1f)) {
            TextButton(onClick = { expanded = true }) {
                Text((state.libraries.find { it.id == state.selectedLibraryId }?.name ?: stringResource(R.string.all_music)) + " ▾")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.all_music)) }, onClick = { expanded = false; vm.selectLibrary("all") })
                state.libraries.forEach { library ->
                    DropdownMenuItem(text = { Text(library.name) }, onClick = { expanded = false; vm.selectLibrary(library.id) })
                }
            }
        }
        if (contribute && target != null) key(target.id) { MemberMusicUpload(vm, target) }
    }
}

@Composable
private fun MemberMusicUpload(vm: MusicViewModel, library: MusicLibrary) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val owner = remember { RequestOwner(vm.repository.session.cacheScope()) }
    var confirm by remember { mutableStateOf(false) }
    var uploading by remember { mutableStateOf(false) }
    val select = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            uploading = true
            try {
                val (name, body) = withContext(Dispatchers.IO) {
                    context.buildMultipartFromUri(uri, "audio") { "application/octet-stream" }
                }
                val part = MultipartBody.Part.createFormData("file", name, body)
                val result = vm.repository.api().addMusicTrack(library.id, part, owner)
                when (result.text("status")) {
                    "pending" -> vm.notify(resources.getString(R.string.sharing_submitted))
                    "conflict" -> vm.notify(resources.getString(R.string.sharing_conflict))
                    else -> {
                        vm.refreshLibraries(recheck = true)
                        vm.notify(resources.getString(R.string.music_added_to, library.name))
                    }
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: HttpException) {
                vm.notify(when (cause.code()) {
                    409 -> resources.getString(R.string.music_add_conflict)
                    400, 413, 422 -> resources.getString(R.string.music_add_invalid)
                    else -> friendlyError(cause)
                })
            } catch (cause: Exception) {
                vm.notify(friendlyError(cause))
            } finally {
                uploading = false
            }
        }
    }
    TextButton({ confirm = true }, enabled = !uploading, modifier = Modifier.testTag("music-contribute")) {
        Icon(Icons.Default.UploadFile, null)
        Text(stringResource(if (uploading) R.string.music_adding else R.string.music_add_track))
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.share_library_target, library.name)) },
        text = { Text(stringResource(if (library.mode == "collaboration") R.string.sharing_music_review else R.string.music_share_visibility)) },
        confirmButton = { TextButton(onClick = { confirm = false; select.launch(arrayOf("audio/*")) }) {
            Text(stringResource(R.string.music_pick_track))
        } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
