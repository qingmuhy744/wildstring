package com.wildstring.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat

internal data class ExternalEbookImport(
    val uri: Uri,
    val fileName: String,
    val formatLabel: String,
)

internal sealed interface ExternalEbookParseResult {
    data object Ignored : ExternalEbookParseResult
    data object Unsupported : ExternalEbookParseResult
    data class Ready(val item: ExternalEbookImport) : ExternalEbookParseResult
}

/** Resolve a display filename and format badge for external VIEW/SEND intents without Android types. */
internal fun resolveExternalEbookName(
    displayName: String?,
    uriSegment: String?,
    mimeType: String?,
): Pair<String, String>? {
    val rawName = displayName?.trim()?.takeIf { it.isNotEmpty() }
        ?: uriSegment?.trim()?.takeIf { it.isNotEmpty() }
    val extFromName = rawName?.substringAfterLast('.', "")?.lowercase()
        ?.takeIf { rawName.contains('.') && it.isNotEmpty() }
    if (extFromName != null) {
        if (!isSupportedEbookExtension(extFromName)) return null
        return rawName to extFromName.uppercase()
    }
    val extFromMime = ebookExtensionFromMime(mimeType) ?: return null
    val fallback = if (!rawName.isNullOrEmpty()) "$rawName.$extFromMime" else "import.$extFromMime"
    return fallback to extFromMime.uppercase()
}

internal fun extractExternalEbookIntent(context: Context, intent: Intent?): ExternalEbookParseResult {
    val action = intent?.action ?: return ExternalEbookParseResult.Ignored
    if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND) {
        return ExternalEbookParseResult.Ignored
    }
    val uri = when (action) {
        Intent.ACTION_VIEW -> intent.data
        else -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
    } ?: return ExternalEbookParseResult.Ignored
    if (uri.scheme !in setOf("content", "file")) return ExternalEbookParseResult.Ignored
    val displayName = if (uri.scheme == "content") {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
    } else null
    val resolvedMime = intent.type?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
        ?: runCatching { context.contentResolver.getType(uri) }.getOrNull()
    val resolved = resolveExternalEbookName(displayName, uri.lastPathSegment, resolvedMime)
        ?: return ExternalEbookParseResult.Unsupported
    return ExternalEbookParseResult.Ready(ExternalEbookImport(uri, resolved.first, resolved.second))
}
