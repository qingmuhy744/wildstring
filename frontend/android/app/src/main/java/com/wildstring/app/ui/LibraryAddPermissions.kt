package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.wildstring.app.R
import com.wildstring.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LibraryAddPermissions(
    repository: Repository,
    libraryId: String,
    name: String,
    music: Boolean,
    close: () -> Unit,
) {
    val owner = remember { RequestOwner(repository.session.cacheScope()) }
    val scope = rememberCoroutineScope()
    var members by remember { mutableStateOf<List<LibraryMember>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt) {
        error = null
        try {
            val api = repository.api()
            members = if (music) api.musicAccess(libraryId, owner).members else api.bookAccess(libraryId, owner).members
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            error = friendlyError(cause)
        }
    }
    fun setGrant(user: LibraryMember, allow: Boolean) {
        saving = true
        error = null
        scope.launch {
            try {
                val api = repository.api()
                val change = AddGrant(allow)
                val grant = if (music) api.changeMusicAddGrant(libraryId, user.id, change, owner)
                    else api.changeBookAddGrant(libraryId, user.id, change, owner)
                members = members?.map { if (it.id == user.id) it.copy(canAdd = grant.canAdd) else it }
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                error = friendlyError(cause)
            } finally {
                saving = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        title = { Text(stringResource(if (music) R.string.music_add_permissions else R.string.books_add_permissions)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium)
                val users = members
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                when {
                    users == null && error != null -> TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.books_retry)) }
                    users == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    users.isEmpty() -> Text(stringResource(if (music) R.string.music_no_shared_members else R.string.books_no_shared_members))
                    else -> LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                        items(users, key = { it.id }) { user ->
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("library-add-${user.id}")
                                    .toggleable(user.canAdd, enabled = !saving, role = Role.Switch) { allow ->
                                        setGrant(user, allow)
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(user.username, Modifier.weight(1f))
                                Switch(checked = user.canAdd, onCheckedChange = null, enabled = !saving)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close, enabled = !saving) { Text(stringResource(R.string.books_close)) } },
    )
}
