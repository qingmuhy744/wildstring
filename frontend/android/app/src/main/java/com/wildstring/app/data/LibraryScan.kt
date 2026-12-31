package com.wildstring.app.data

import retrofit2.HttpException

internal enum class ScanKind { Music, Books }
internal data class LibraryScan(val kind: ScanKind, val id: String, val name: String)
internal sealed interface ScanResult {
    data class Books(val added: Long, val updated: Long, val errors: Long) : ScanResult
    data object Completed : ScanResult
    data object Partial : ScanResult
    data object Failed : ScanResult
    data object Busy : ScanResult
    data object Denied : ScanResult
}

internal val BookLibrary.canScan: Boolean
    get() = displayed && role == LibraryRole.Manager && storageBackend == "local"

internal suspend fun Api.scanLibrary(target: LibraryScan, owner: RequestOwner): ScanResult {
    val response = when (target.kind) {
        ScanKind.Music -> scanMusicLibrary(target.id, owner)
        ScanKind.Books -> scanBookLibrary(target.id, owner)
    }
    val body = response.body()
    return when (response.code()) {
        200 -> when (body?.text("status")) {
            "completed", "completed_with_errors" -> when (target.kind) {
                ScanKind.Books -> ScanResult.Books(body.number("added_books"), body.number("updated_books"), body.number("errors"))
                ScanKind.Music -> if (body.text("status") == "completed") ScanResult.Completed else ScanResult.Partial
            }
            else -> ScanResult.Failed
        }
        403, 404 -> ScanResult.Denied
        409 -> ScanResult.Busy
        else -> throw HttpException(response)
    }
}
