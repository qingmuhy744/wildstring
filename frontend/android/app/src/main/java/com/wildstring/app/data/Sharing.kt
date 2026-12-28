package com.wildstring.app.data

import com.google.gson.annotations.SerializedName

data class Sharing(
    val spaces: List<SharingSpace> = emptyList(),
    val submissions: List<Submission> = emptyList(),
    val podcasts: List<SharedShow> = emptyList(),
) {
    val directory get() = spaces.find { it.kind == "podcast" }
}

enum class LibraryRole {
    @SerializedName("viewer") Viewer,
    @SerializedName("contributor") Contributor,
    @SerializedName("editor") Editor,
    @SerializedName("manager") Manager,
}

val LibraryRole?.mayAdd get() = this != null && this >= LibraryRole.Contributor
val LibraryRole?.mayEdit get() = this != null && this >= LibraryRole.Editor

data class SharingSpace(
    val kind: String, val id: String, val name: String, val role: LibraryRole,
    val displayed: Boolean,
    @SerializedName("require_confirmation") val requireConfirmation: Boolean,
    @SerializedName("storage_mode") val storageMode: String? = null,
    @SerializedName("storage_backend") val storageBackend: String? = null,
    @SerializedName("cover_url") val coverUrl: String? = null,
) {
    fun acceptsUpload(isOwner: Boolean) = role.mayAdd && if (storageBackend == "gdrive") {
        isOwner && role == LibraryRole.Manager
    } else storageMode == "copy"

    val needsConfirmation get() = requireConfirmation && role != LibraryRole.Manager
}

data class LibraryMember(val id: String, val username: String, val role: LibraryRole?)
data class LibraryMembers(val members: List<LibraryMember>)

data class MissingTrack(
    val id: String, val title: String, val artists: List<String>, val album: String?,
    @SerializedName("duration_ms") val durationMs: Long,
    val loved: Boolean, @SerializedName("play_count") val playCount: Int,
    @SerializedName("listened_ms") val listenedMs: Long, val position: Int?,
)

data class SharedShow(val id: String, val title: String, val author: String?, val followed: Boolean)
data class TrashedBook(val id: String, val title: String, @SerializedName("library_id") val libraryId: String)

data class Submission(
    val id: String, val kind: String, val title: String, val submitter: String,
    @SerializedName("library_name") val libraryName: String,
    val version: Int, val status: String, val reason: String?, val mine: Boolean,
    @SerializedName("can_review") val canReview: Boolean,
    @SerializedName("can_edit") val canEdit: Boolean,
    @SerializedName("can_resolve") val canResolve: Boolean,
    @SerializedName("can_withdraw") val canWithdraw: Boolean,
    @SerializedName("can_resubmit") val canResubmit: Boolean,
    val filename: String?, val description: String?, val author: String?,
    @SerializedName("preview_url") val previewUrl: String?,
    @SerializedName("preview_type") val previewType: String?,
    @SerializedName("source_url") val sourceUrl: String?,
)
