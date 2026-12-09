package com.wildstring.app.data

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException

private val seriesFields = listOf("series_name", "series_index")
private val listFields = setOf("authors", "narrators", "tags")
private val listSeparators = Regex("[,，、]")
private val metadataGroups = listOf(
    listOf("title"), listOf("authors"), listOf("narrators"), seriesFields,
    listOf("description"), listOf("subtitle"), listOf("publisher"), listOf("published_year"),
    listOf("language"), listOf("isbn10"), listOf("isbn13"), listOf("tags"),
)

internal fun JsonElement?.bookMetadataText(): String = when {
    this == null || isJsonNull -> ""
    isJsonArray -> asJsonArray.joinToString(", ") { it.asString }
    else -> asString
}

internal class BookMetadataSnapshot(response: JsonObject, fallbackVersion: Int? = null) {
    val version = response["metadata_version"]?.takeUnless { it.isJsonNull }?.asInt ?: fallbackVersion
    private val values = metadataGroups.flatten().associateWith { response[it] ?: JsonNull.INSTANCE }
    private val locks = response.getAsJsonArray("locked_fields")?.map { it.asString }.orEmpty().toSet()
    val fields = values.mapValues { it.value.bookMetadataText() }

    fun isValidDraft(draft: Map<String, String>): Boolean {
        val series = draft["series_index"].orEmpty().trim()
        val year = draft["published_year"].orEmpty().trim()
        return draft.getOrDefault("title", fields.getValue("title")).isNotBlank() &&
            (series.isEmpty() || series.toDoubleOrNull()?.let { it in 0.0..9999.0 } == true) &&
            (year.isEmpty() || year.toIntOrNull()?.let { it in 0..9999 } == true)
    }

    fun manualChanges(draft: Map<String, String>): JsonObject = JsonObject().apply {
        for ((field, input) in draft) {
            val value = input.trim()
            if (value == fields.getValue(field).trim()) continue
            val encoded = when {
                field in listFields -> JsonArray().apply {
                    value.split(listSeparators).map(String::trim).filter(String::isNotEmpty).forEach { add(it) }
                }
                value.isEmpty() -> JsonNull.INSTANCE
                field == "series_index" -> JsonPrimitive(value.toDouble())
                field == "published_year" -> JsonPrimitive(value.toInt())
                else -> JsonPrimitive(value)
            }
            if (encoded != values[field]) add(field, encoded)
        }
        if (seriesFields.any(::has)) {
            for (field in seriesFields) if (!has(field)) add(field, values.getValue(field))
        }
    }

    fun candidateChanges(fields: JsonObject): JsonObject = fields.deepCopy().apply {
        if (seriesFields.any(::has)) {
            for (field in seriesFields) if (!has(field)) add(field, values.getValue(field))
        }
        remove("metadata_version")
    }.withBookMetadataVersion(version)

    fun conflicts(changes: JsonObject, latest: BookMetadataSnapshot): List<List<String>> =
        metadataGroups.filter { group ->
            group.any(changes::has) && group.any { field ->
                (values[field] != latest.values[field] || (field in locks) != (field in latest.locks)) &&
                    (!changes.has(field) || changes[field] != latest.values[field] || field !in latest.locks)
            }
        }
}

internal fun JsonObject.withBookMetadataVersion(version: Int?): JsonObject = deepCopy().apply {
    // The API rejects explicit null. Older servers may omit the version entirely.
    if (version == null) remove("metadata_version") else addProperty("metadata_version", version)
}

internal data class BookMetadataReview(
    val latest: BookMetadataSnapshot,
    val changes: JsonObject,
    val groups: List<List<String>>,
) {
    fun resolve(useRemote: Set<List<String>>): JsonObject = changes.deepCopy().apply {
        useRemote.flatten().forEach { remove(it) }
    }
}

internal data class BookMetadataDraftRebase(
    val draft: Map<String, String>,
    val review: BookMetadataReview?,
)

internal fun BookMetadataSnapshot.rebaseDraft(
    draft: Map<String, String>,
    latest: BookMetadataSnapshot,
    applied: Set<String>,
): BookMetadataDraftRebase {
    val remaining = draft - applied
    val changes = manualChanges(remaining)
    val groups = conflicts(changes, latest)
    return BookMetadataDraftRebase(
        remaining.filterKeys(changes::has),
        if (groups.isEmpty()) null else BookMetadataReview(latest, changes, groups),
    )
}

internal sealed interface BookMetadataSave {
    data class Saved(val snapshot: BookMetadataSnapshot) : BookMetadataSave
    data class Review(val review: BookMetadataReview) : BookMetadataSave
    data class RefreshFailed(val error: Exception, val retry: suspend () -> BookMetadataSave) : BookMetadataSave
}

internal suspend fun saveBookMetadata(
    base: BookMetadataSnapshot,
    changes: JsonObject,
    refresh: suspend () -> BookMetadataSnapshot,
    patch: suspend (JsonObject) -> BookMetadataSnapshot,
): BookMetadataSave {
    suspend fun attempt(snapshot: BookMetadataSnapshot): BookMetadataSnapshot? =
        try {
            patch(changes.withBookMetadataVersion(snapshot.version))
        } catch (error: HttpException) {
            if (!error.isBookMetadataConflict()) throw error
            null
        }

    suspend fun inspect(snapshot: BookMetadataSnapshot, mayMerge: Boolean): BookMetadataSave {
        val latest = try {
            refresh()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return BookMetadataSave.RefreshFailed(error) { inspect(snapshot, mayMerge) }
        }
        val groups = snapshot.conflicts(changes, latest)
        if (mayMerge && groups.isEmpty()) {
            return attempt(latest)?.let { BookMetadataSave.Saved(it) } ?: inspect(latest, false)
        }
        return BookMetadataSave.Review(BookMetadataReview(latest, changes, groups))
    }

    return attempt(base)?.let { BookMetadataSave.Saved(it) } ?: inspect(base, true)
}
