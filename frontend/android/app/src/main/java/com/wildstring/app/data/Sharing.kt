package com.wildstring.app.data

import com.google.gson.annotations.SerializedName

data class Sharing(
    val spaces: List<SharingSpace> = emptyList(),
    val submissions: List<Submission> = emptyList(),
    val podcasts: List<SharedShow> = emptyList(),
) {
    val directory get() = spaces.find { it.kind == "podcast" }
}

data class SharingSpace(
    val kind: String, val id: String, val name: String, val mode: String,
    @SerializedName("can_add") val canAdd: Boolean,
    @SerializedName("can_manage") val canManage: Boolean,
)

data class SharedShow(val id: String, val title: String, val author: String?, val followed: Boolean)
data class ShareBook(@SerializedName("library_id") val libraryId: String, val fields: List<String>)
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
    @SerializedName("preview_token") val previewToken: String?,
)

data class SubmissionDecision(
    val version: Int,
    @SerializedName("preview_token") val previewToken: String? = null,
    val reason: String? = null,
    val title: String? = null,
)
