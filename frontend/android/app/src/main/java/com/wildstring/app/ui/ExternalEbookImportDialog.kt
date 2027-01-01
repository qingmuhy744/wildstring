package com.wildstring.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import com.wildstring.app.data.*
import com.wildstring.app.ui.designsystem.WildSpinner
import com.wildstring.app.ui.designsystem.WildStringSpacing
import com.wildstring.app.ui.designsystem.SpinnerSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.HttpException

@Composable
internal fun ExternalEbookImportDialog(
    vm: MusicViewModel,
    item: ExternalEbookImport,
    isOwner: Boolean,
    close: () -> Unit,
) {
    val repository = vm.repository
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vmState by vm.state.collectAsStateWithLifecycle()
    var loadingLibraries by remember(item) { mutableStateOf(vm.shelf.libraries == null) }
    var librariesError by remember(item) { mutableStateOf<String?>(null) }
    var submitting by remember(item) { mutableStateOf(false) }
    var submitError by remember(item) { mutableStateOf<String?>(null) }

    LaunchedEffect(item, vm.shelf.libraries) {
        if (vm.shelf.libraries == null) {
            loadingLibraries = true
            librariesError = null
            try {
                vm.shelf.libraries = repository.api().bookLibraries().items
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                librariesError = friendlyError(cause)
            } finally {
                loadingLibraries = false
            }
        } else {
            loadingLibraries = false
        }
    }

    val bookLibraries = vm.shelf.libraries.orEmpty()
    val targets = vmState.sharing.data?.spaces.orEmpty().filter { space ->
        space.kind == "book" && space.acceptsUpload(isOwner) &&
            bookLibraries.any { it.id == space.id && (it.storageBackend != "gdrive" || it.ebookUploadEnabled == true) }
    }
    var selectedLibrary by remember(item, targets) {
        mutableStateOf(targets.singleOrNull()?.id)
    }
    val chosen = targets.firstOrNull { it.id == selectedLibrary }

    AlertDialog(
        onDismissRequest = { if (!submitting) close() },
        title = { Text(stringResource(R.string.books_import_external_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(WildStringSpacing.related),
                ) {
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small) {
                        Text(
                            item.formatLabel,
                            Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    Text(
                        item.fileName,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                when {
                    loadingLibraries -> Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                        WildSpinner(SpinnerSize.Md20)
                    }
                    librariesError != null -> Text(
                        librariesError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    targets.isEmpty() -> Text(
                        stringResource(R.string.books_upload_library_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> {
                        Text(
                            stringResource(R.string.books_import_external_choose_library),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Column(Modifier.selectableGroup()) {
                            targets.forEach { library ->
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .testTag("external-target-${library.id}")
                                        .selectable(selectedLibrary == library.id, role = Role.RadioButton) {
                                            selectedLibrary = library.id
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    RadioButton(selectedLibrary == library.id, null)
                                    Text(library.name)
                                }
                            }
                        }
                        if (chosen != null) Text(
                            stringResource(if (chosen.needsConfirmation) R.string.confirm_upload else R.string.direct_upload, chosen.name),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                submitError?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !submitting && chosen != null,
                modifier = Modifier.testTag("external-import-confirm"),
                onClick = {
                    val target = chosen ?: return@TextButton
                    scope.launch {
                        submitting = true
                        submitError = null
                        try {
                            val part = withContext(Dispatchers.IO) {
                                context.buildMultipartFromUri(item.uri, item.formatLabel.lowercase(), ::ebookUploadMimeType)
                            }
                            val reqOwner = RequestOwner(repository.session.cacheScope())
                            val result = repository.api().uploadEbook(
                                target.id.toRequestBody("text/plain".toMediaType()),
                                part,
                                reqOwner,
                            )
                            val status = result.text("status")
                            val bookId = result.text("id")
                            vm.refreshSharing()
                            vm.shelf.books.value = null
                            if (status == "pending") {
                                vm.notify(AppLanguage.string(R.string.sharing_submitted))
                                close()
                            } else if (!bookId.isNullOrBlank()) {
                                vm.notify(AppLanguage.string(R.string.sharing_published))
                                close()
                                vm.openBookDetail(bookId, resumeReading = true)
                            } else {
                                vm.notify(AppLanguage.string(R.string.sharing_published))
                                close()
                            }
                        } catch (cause: CancellationException) {
                            throw cause
                        } catch (cause: HttpException) {
                            submitError = ebookUploadErrorMessage(cause, item.formatLabel)
                        } catch (cause: Exception) {
                            submitError = friendlyError(cause)
                        } finally {
                            submitting = false
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.books_import_external_confirm))
            }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = close) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

internal fun ebookUploadErrorMessage(cause: HttpException, formatLabel: String? = null): String {
    val detail = parseAgentErrorCode(extractHttpErrorDetail(cause))
    return when {
        cause.code() == 413 || detail == "ebook_too_large" -> AppLanguage.string(R.string.books_upload_too_large)
        cause.code() == 422 && detail == "drm_protected_ebook" -> AppLanguage.string(R.string.books_upload_drm_protected)
        cause.code() == 422 && detail == "unsupported_mobi_huff_cdic" -> AppLanguage.string(R.string.books_upload_huff_cdic)
        cause.code() == 422 && detail == "unsupported_ebook_format" -> AppLanguage.string(R.string.books_upload_unsupported_format)
        cause.code() == 422 && formatLabel.equals("PDF", ignoreCase = true) -> AppLanguage.string(R.string.pdf_invalid)
        cause.code() in setOf(413, 422) -> AppLanguage.string(R.string.books_upload_failed)
        else -> friendlyError(cause)
    }
}
