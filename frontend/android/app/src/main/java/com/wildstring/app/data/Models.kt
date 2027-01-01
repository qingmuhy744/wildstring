package com.wildstring.app.data

import androidx.annotation.StringRes
import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.annotations.JsonAdapter
import com.google.gson.annotations.SerializedName
import com.wildstring.app.AppLanguage
import com.wildstring.app.R
import java.lang.reflect.Type

data class DiscSummary(val number: Int, @SerializedName("track_count") val trackCount: Int,
    @SerializedName("duration_ms") val durationMs: Long, val offset: Int)
data class Page<T>(val items: List<T>, val total: Int, val limit: Int, val offset: Int, val discs: List<DiscSummary>? = null)
data class Account(val id: String, val username: String,
    val profile: String = "user", val enabled: Boolean = true, val version: Int = 1,
    @SerializedName("display_name") val displayName: String? = null,
    val email: String? = null,
    /** Interface language stored on the account: "auto" | "zh" | "en". */
    val language: String? = null) {
    val isOwner: Boolean get() = profile == "owner"
}
data class ProfileUpdate(
    val version: Int,
    val username: String,
    @SerializedName("display_name") val displayName: String = "",
    val email: String = ""
)
data class PreferencesUpdate(val language: String)
data class ServerInfo(val instance_id: String, val name: String, val connection_policy: String)
data class ServerBuild(
    @SerializedName("build_number") val buildNumber: Int? = null,
    @SerializedName("commit_sha") val commitSha: String? = null,
    @SerializedName("commit_time") val commitTime: String? = null,
    val dirty: Boolean? = null,
)
data class AuthStatus(
    val configured: Boolean = false,
    val authenticated: Boolean = false,
    val user: Account? = null,
    val version: String? = null,
    val server: ServerInfo? = null,
    val build: ServerBuild? = null,
    val capabilities: List<String> = emptyList(),
) {
    val supportsRichMetadataFilters: Boolean get() = authenticated && "rich_metadata_filters" in capabilities
}
data class PasswordChange(@SerializedName("current_password") val currentPassword: String, @SerializedName("new_password") val newPassword: String)
data class LoginRequest(val username: String, val password: String)
class QrLoginRequest(
    val request_id: String, val poll_token: String, val code: String, val qr_png: String,
    val expires_in: Long, val interval: Long,
)
class QrPoll(val request_id: String, val poll_token: String)
data class QrLoginStatus(val status: String)
data class QrInspection(val request_id: String)
data class QrDecision(val request_id: String, val approve: Boolean)
data class QrTarget(val code: String, val device: String, val transport: String, val expires_in: Long)
data class LoginDevices(val items: List<LoginDevice>)
data class LoginDevice(
    val id: String, val device: String, val current: Boolean, val transport: String,
    val created_at: String, val last_seen_at: String, val expires_at: String,
)
// The no-arg constructor handles missing keys. Explicit nulls also occur in older caches.
private class EmptyIfNull : JsonDeserializer<List<*>> {
    override fun deserialize(json: JsonElement, type: Type, context: JsonDeserializationContext): List<*> =
        if (json.isJsonNull) emptyList<Any>() else context.deserialize(json, type)
}

data class TrackSplitGroup(
    @SerializedName("mother_track") val motherTrack: Track,
    @SerializedName("child_ids") val childIds: List<String>,
)
data class Track(
    val id: String, val title: String, val artists: List<String>, val album: String?,
    @SerializedName("duration_ms") val durationMs: Long,
    @SerializedName("has_cover") val hasCover: Boolean = false,
    @SerializedName("play_count") val playCount: Int = 0, @SerializedName("listened_ms") val listenedMs: Long = 0,
    @SerializedName("last_played_at") val lastPlayedAt: String? = null,
    val loved: Boolean = false, val format: String = "", val status: String = "available",
    @SerializedName("album_id") val albumId: String? = null,
    @SerializedName("track_number") val trackNumber: Int? = null,
    @SerializedName("disc_number") val discNumber: Int? = null,
    val podcast: PodcastTrackInfo? = null,
    @SerializedName("library_id") val libraryId: String? = null,
    @SerializedName("artist_credit") val artistCredit: String = "",
    @SerializedName("album_artist_credit") val albumArtistCredit: String = "",
    val composers: List<String> = emptyList(),
    val lyricists: List<String> = emptyList(),
    val arrangers: List<String> = emptyList(),
    val vocalists: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    @SerializedName("release_date") val releaseDate: String? = null,
    @SerializedName("original_date") val originalDate: String? = null,
    val label: String? = null,
    @SerializedName("catalog_number") val catalogNumber: String? = null,
    val description: String = "",
    val bookClip: BookCastClip? = null,
    val version: String? = null,
    @SerializedName("part_number") val partNumber: Int? = null,
    @SerializedName("split_source_id") val splitSourceId: String? = null,
    @JsonAdapter(EmptyIfNull::class, nullSafe = false)
    @SerializedName("split_children") val splitChildren: List<String> = emptyList(),
    @JsonAdapter(EmptyIfNull::class, nullSafe = false)
    val alternates: List<Track> = emptyList(),
    @SerializedName("split_group") val splitGroup: TrackSplitGroup? = null,
    val codec: String? = null,
) {
    // Gson uses this constructor for cached and network tracks with absent fields.
    @androidx.annotation.Keep
    private constructor() : this("", "", emptyList(), null, 0)

    val artist: String get() = artists.joinToString(" / ").ifBlank { AppLanguage.string(R.string.model_artist_unknown) }
    val podcastEpisodeId: String? get() = podcastEpisodeId(id)
    val isPodcast: Boolean get() = podcastEpisodeId != null
    val mayHaveCover: Boolean get() = hasCover || !album.isNullOrBlank() || !albumId.isNullOrBlank() || isPodcast
    val coverId: String? get() = id.takeIf { mayHaveCover }
    @get:StringRes
    val unavailableReasonRes: Int? get() = when (status) {
        "missing" -> R.string.model_unavailable_missing
        "unreadable" -> R.string.model_unavailable_unreadable
        else -> null
    }
    val unavailableReason: String? get() = unavailableReasonRes?.let { AppLanguage.string(it) }
    val isAvailable: Boolean get() = unavailableReason == null
}
data class PodcastTrackInfo(val podcastId: String, val coverUrl: String = "", val resumePositionMs: Long = 0L)
data class Album(val id: String, val title: String, val artists: List<String>,
    @SerializedName("track_count") val trackCount: Int,
    @SerializedName("cover_track_id") val coverTrackId: String?,
    @SerializedName("release_date") val releaseDate: String? = null,
    val label: String? = null, val genres: List<String>? = null,
    val description: String? = null, @SerializedName("metadata_version") val metadataVersion: Long = 0,
    @SerializedName("library_id") val libraryId: String? = null,
) {
    val metadataLine: String get() = listOfNotNull(releaseDate?.take(4), label, genres?.joinToString(" / "))
        .filter { it.isNotBlank() }.joinToString(" · ")
}
data class Artist(val id: String, val name: String, @SerializedName("track_count") val trackCount: Int,
    @SerializedName("cover_track_id") val coverTrackId: String?)
data class Playlist(val id: String, val name: String, val kind: String, val version: Int,
    @SerializedName("track_count") val trackCount: Int,
    @SerializedName("cover_track_id") val coverTrackId: String?, @SerializedName("definition") private val definitionValue: com.google.gson.JsonElement? = null) {
    val definition: com.google.gson.JsonObject? get() = definitionValue?.takeIf { it.isJsonObject }?.asJsonObject
}
data class LyricWord(@SerializedName("start_ms") val startMs: Long, @SerializedName("end_ms") val endMs: Long, val text: String)
data class LyricLine(@SerializedName("time_ms") val timeMs: Long?, val text: String, val words: List<LyricWord>? = null,
    val translation: String? = null, val romanization: String? = null)
data class Lyrics(val kind: String = "none", val lines: List<LyricLine> = emptyList(), val source: String? = null)
data class FavoriteRequest(val loved: Boolean)
data class PlaylistRequest(
    val name: String,
    val kind: String = "manual",
    val definition: com.google.gson.JsonObject? = null,
    @SerializedName("track_ids") val trackIds: List<String>? = null,
)
data class RenamePlaylist(val name: String, val version: Int)
data class AddTracks(val version: Int, @SerializedName("track_ids") val trackIds: List<String>)
data class ListeningRequest(@SerializedName("session_id") val sessionId: String,
    @SerializedName("track_id") val trackId: String, @SerializedName("listened_ms") val listenedMs: Long,
    @SerializedName("started_at") val startedAt: Double? = null, val state: String = "paused")
fun formatTime(ms: Long): String {
    val totalSeconds = ms.coerceAtLeast(0) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
}

internal data class AudioOutput(val codec: String, @SerializedName("bitrate_kbps") val bitrateKbps: Int? = null)
internal data class PlaybackPlan(val mode: String, val reason: String?, val output: AudioOutput,
    @SerializedName("duration_ms") val durationMs: Long, @SerializedName("start_ms") val startMs: Long,
    @SerializedName("stream_url") val streamUrl: String)


data class LastfmStatus(val configured: Boolean, val connected: Boolean, val username: String?,
    val scrobble: Boolean, @SerializedName("now_playing") val nowPlaying: Boolean,
    @SerializedName("needs_auth") val needsAuth: Boolean = false, val version: Int)
data class LastfmPreferences(val version: Int, val scrobble: Boolean, @SerializedName("now_playing") val nowPlaying: Boolean)
data class AuthorizationUrl(val url: String)


data class PlaylistUpdate(val name: String, val version: Int, val definition: com.google.gson.JsonObject? = null, val kind: String = "manual")
data class ListeningSummary(@SerializedName("play_count") val playCount: Long = 0,
    @SerializedName("listened_ms") val listenedMs: Long = 0,
    @SerializedName("tracks_played") val playedTracks: Int = 0, @SerializedName("favorites") val lovedTracks: Int = 0)
data class SharedPlayback(val version: Int = 0, @SerializedName("device_id") val deviceId: String = "",
    @SerializedName("track_ids") val trackIds: List<String> = emptyList(), val index: Int = 0,
    @SerializedName("position_ms") val positionMs: Long = 0, val mode: String = "sequential",
    @SerializedName("updated_at") val updatedAt: String? = null,
    @SerializedName("playback_state") val playbackState: String = "unknown",
    @SerializedName("paused_at") val pausedAt: String? = null,
    @SerializedName("handoff_supported") val handoffSupported: Boolean = false,
    @SerializedName("handoff_eligible") val handoffEligible: Boolean = false,
    @SerializedName("long_form") val longForm: LongFormHandoff? = null)
data class LongFormHandoff(
    val kind: String,
    @SerializedName("content_id") val contentId: String,
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("paused_at") val pausedAt: String,
    val version: Long,
    val title: String, val subtitle: String,
    @SerializedName("position_ms") val positionMs: Long,
    val source: String? = null,
    @SerializedName("chapter_index") val chapterIndex: Int? = null,
    @SerializedName("playback_rate") val playbackRate: Float = 1f,
)
data class HomeRecommendations(
    @SerializedName("resume_track") val resumeTrack: Track? = null,
    @SerializedName("position_ms") val positionMs: Long = 0,
    @SerializedName("resume_episode") val resumeEpisode: HomeEpisode? = null,
    @SerializedName("resume_book") val resumeBook: BookSummary? = null,
    val episodes: List<HomeEpisode> = emptyList(),
    val albums: List<Album> = emptyList(),
    val books: List<BookSummary> = emptyList(),
)

data class HomeEpisode(
    val id: String,
    val title: String?,
    @SerializedName("podcast_id") val podcastId: String,
    @SerializedName("podcast_title") val podcastTitle: String,
    @SerializedName("cover_url") val coverUrl: String?,
    @SerializedName("position_seconds") val positionSeconds: Int = 0,
    val completed: Boolean = false,
)

data class RecommendationItem(val track: Track, val reason: String = "",
    @SerializedName("source_ids") val sourceIds: List<String>? = emptyList())
data class RecommendationSourceStatus(val id: String = "", val status: String = "", val matched: Int = 0,
    val cached: Boolean = false, @SerializedName("error_code") val errorCode: String? = null,
    @SerializedName("candidate_count") val candidateCount: Int = 0, val unmatched: Int = 0)
data class RecommendationWarning(val source: String = "", val code: String = "", val region: String? = null)
data class DailyRecommendations(val id: String = "", val date: String = "", val items: List<RecommendationItem> = emptyList(), val engine: String = "local",
    @SerializedName("connection_id") val connectionId: String = "local",
    @SerializedName("source_status") val sourceStatus: List<RecommendationSourceStatus> = emptyList(),
    val warnings: List<RecommendationWarning> = emptyList(), val degraded: Boolean = false)
data class RecommendationSourceCapabilities(
    val sources: List<String> = emptyList(),
    @SerializedName("external_sources") val externalSources: List<String> = emptyList(),
)

data class RecommendationPreferences(val version: Int = 1, @SerializedName("use_ai") val useAi: Boolean = false,
    @SerializedName("use_lastfm") val useLastfm: Boolean = false, val count: Int = 20,
    @SerializedName("connection_id") val connectionId: String = "local",
    val sources: List<String> = listOf("personal", "community", "discovery", "revisit"),
    @SerializedName("lastfm_tags") val lastfmTags: List<String> = emptyList(),
    @SerializedName("daily_enabled") val dailyEnabled: Boolean = false,
    @SerializedName("daily_time") val dailyTime: String = "00:00",
    @SerializedName("external_enabled") val externalEnabled: Boolean = false,
    @SerializedName("external_refresh_days") val externalRefreshDays: Int = 7,
    @SerializedName("external_sources") val externalSources: List<String> = listOf("lastfm_charts", "lastfm_tags", "lastfm_artists"),
    @SerializedName("external_use_ai") val externalUseAi: Boolean = false,
    @SerializedName("external_call_limit") val externalCallLimit: Int = 6,
    @SerializedName("source_capabilities") val sourceCapabilities: RecommendationSourceCapabilities = RecommendationSourceCapabilities())

fun RecommendationPreferences.writeBody(): com.google.gson.JsonObject =
    networkGson().toJsonTree(this).asJsonObject.apply {
        remove("source_capabilities")
        remove("use_ai")
        remove("use_lastfm")
    }

data class RecommendationFeedback(@SerializedName("event_id") val eventId: String = java.util.UUID.randomUUID().toString(),
    @SerializedName("track_id") val trackId: String, val action: String)
data class DiscoveryRequest(val prompt: String, val limit: Int = 20,
    @SerializedName("connection_id") val connectionId: String = "local", val sources: List<String>? = null)
data class DiscoveryResult(val title: String = "", val items: List<RecommendationItem> = emptyList(), val mode: String = "local", val warning: String? = null,
    @SerializedName("connection_id") val connectionId: String = "local",
    @SerializedName("source_status") val sourceStatus: List<RecommendationSourceStatus> = emptyList(),
    val warnings: List<RecommendationWarning> = emptyList(), val degraded: Boolean = false)
data class ListeningRankingItem(val rank: Int, val track: Track,
    @SerializedName("play_count") val playCount: Long = 0, @SerializedName("listened_ms") val listenedMs: Long = 0, val reason: String = "")
data class ListeningRankings(val items: List<ListeningRankingItem> = emptyList(), val total: Int = 0,
    val limit: Int = 20, val offset: Int = 0, val scope: String = "personal", val period: String = "30d", val metric: String = "plays")

data class ExternalMusicEvidence(val source: String = "", val summary: String = "", val url: String? = null)
data class ExternalMusicItem(@SerializedName("external_id") val externalId: String, val name: String,
    val artists: List<String>, val album: String? = null, @SerializedName("source_url") val sourceUrl: String? = null,
    val reason: String = "", val evidence: List<ExternalMusicEvidence> = emptyList(),
    @SerializedName("local_track") val localTrack: Track? = null, val wanted: Boolean = false,
    @SerializedName("local_versions") val localVersions: List<Track>? = null) {
    val inLibrary: Boolean get() = localTrack != null || !localVersions.isNullOrEmpty()
}
data class ExternalMusicResult(val id: String? = null, val items: List<ExternalMusicItem> = emptyList(), val status: String = "disabled",
    @SerializedName("generated_at") val generatedAt: String? = null, @SerializedName("next_refresh_at") val nextRefreshAt: String? = null,
    val cached: Boolean = false, val stale: Boolean = false, val warnings: List<RecommendationWarning> = emptyList(), val degraded: Boolean = false,
    @SerializedName("source_status") val sourceStatus: List<RecommendationSourceStatus> = emptyList(),
    @SerializedName("connection_id") val connectionId: String = "local")
data class ExternalMusicFeedback(@SerializedName("external_id") val externalId: String, val action: String)


data class SharedPlaybackWrite(val version: Int, @SerializedName("device_id") val deviceId: String,
    @SerializedName("track_ids") val trackIds: List<String>, val index: Int,
    @SerializedName("position_ms") val positionMs: Long, val mode: String)
fun SharedPlayback.writeBody(includePlaybackState: Boolean = true): com.google.gson.JsonObject =
    networkGson().toJsonTree(SharedPlaybackWrite(version, deviceId, trackIds, index, positionMs, mode)).asJsonObject.apply {
        if (includePlaybackState) addProperty("playback_state", playbackState)
    }
fun networkGson(): com.google.gson.Gson = com.google.gson.GsonBuilder().serializeNulls().create()

/** Server-owned order and offsets, shared by all clients (including Chinese pinyin). */
data class BrowseGroup(val key: String, val offset: Int?, val count: Int)
data class BrowseIndex(val kind: String, val total: Int, val groups: List<BrowseGroup>)

data class PodcastLibrary(val id: String, val name: String, val role: LibraryRole)

data class PodcastSummary(
    val id: String,
    val title: String,
    val author: String = "",
    val description: String = "",
    @SerializedName("feed_url") val feedUrl: String,
    @SerializedName("cover_url") val coverUrl: String = "",
    @SerializedName("auto_update") val autoUpdate: Boolean = true,
    @SerializedName("update_interval_minutes") val updateIntervalMinutes: Int = 60,
    @SerializedName("last_updated_at") val lastUpdatedAt: String? = null,
    @SerializedName("slow_download") val slowDownload: Boolean = false,
    @SerializedName("max_retries") val maxRetries: Int = 3,
    @SerializedName("retry_backoff_base") val retryBackoffBase: Int = 5,
    @SerializedName("created_at") val createdAt: String = "",
    @SerializedName("total_episodes") val totalEpisodes: Int = 0,
    @SerializedName("unplayed_episodes") val unplayedEpisodes: Int = 0,
    val publisher: PodcastPublisher? = null,
    @SerializedName("publisher_version") val publisherVersion: Int = 1,
    val followed: Boolean = false,
    val libraries: List<PodcastLibrary>? = null,
    @SerializedName("can_manage") val canManage: Boolean = false,
    @SerializedName("can_edit") val canEdit: Boolean = false,
) {
    val managedLibrary get() = libraries?.find { it.role == LibraryRole.Manager }
    val editableLibrary get() = managedLibrary ?: libraries?.find { it.role == LibraryRole.Editor }
}

data class MusicLibrarySource(val id: String, val root: String)
data class MusicLibrary(val id: String, val name: String, val enabled: Boolean = true,
    val version: Int = 1,
    val sources: List<MusicLibrarySource>? = null, @SerializedName("managed_root") val managedRoot: String? = null,
    val role: LibraryRole? = null, val displayed: Boolean = false,
    @SerializedName("require_confirmation") val requireConfirmation: Boolean = false,
    @SerializedName("storage_backend") val storageBackend: String? = null,
)
data class AccountList(val items: List<Account>)
data class PodcastFollow(val followed: Boolean)
data class PodcastDownloadSettings(val version: Int = 1,
    @SerializedName("download_policy") val downloadPolicy: String = "none",
    @SerializedName("retention_policy") val retentionPolicy: String = "keep",
    val active: Boolean = false,
    @SerializedName("slow_download") val slowDownload: Boolean = false)
data class PodcastDownloadSettingsUpdate(val version: Int,
    @SerializedName("download_policy") val downloadPolicy: String,
    @SerializedName("retention_policy") val retentionPolicy: String)

data class PodcastPublisher(val id: String, val name: String,
    @SerializedName("podcast_count") val podcastCount: Int = 0)
data class PodcastPublisherDetail(val publisher: PodcastPublisher, val podcasts: List<PodcastSummary>)
data class PodcastPublisherAssignment(val version: Int,
    @SerializedName("publisher_id") val publisherId: String? = null, val name: String? = null)

data class PodcastEpisode(
    val id: String,
    @SerializedName("podcast_id") val podcastId: String,
    val guid: String,
    val title: String,
    val description: String = "",
    @SerializedName("audio_url") val audioUrl: String,
    @SerializedName("duration_seconds") val durationSeconds: Int = 0,
    @SerializedName("pub_date") val pubDate: String = "",
    @SerializedName("episode_number") val episodeNumber: Int? = null,
    @SerializedName("season_number") val seasonNumber: Int? = null,
    @SerializedName("created_at") val createdAt: String = "",
    @SerializedName("position_seconds") val positionSeconds: Int = 0,
    @SerializedName("last_listened_at") val lastListenedAt: String? = null,
    val completed: Boolean = false,
    val loved: Boolean = false,
    val favorite: Boolean = false,
    @SerializedName("resource_saved") val resourceSaved: Boolean = false,
    @SerializedName("resource_automatic") val resourceAutomatic: Boolean = false,
    @SerializedName("resource_playback_cached") val resourcePlaybackCached: Boolean = false,
    @SerializedName("download_status") val downloadStatus: String = "none",
    @SerializedName(value = "mime_type", alternate = ["audio_mime_type", "content_type"]) val mimeType: String? = null,
) {
    val isFavorite: Boolean get() = loved || favorite
    val resumePositionMs: Long get() = if (completed) 0L else positionSeconds.coerceAtLeast(0).toLong() * 1000L

    fun toTrack(podcast: PodcastSummary): Track = Track(
        id = "podcast_ep_$id",
        title = title,
        artists = listOf(podcast.author.ifBlank { podcast.title }),
        album = podcast.title,
        durationMs = durationSeconds.toLong() * 1000L,
        hasCover = podcastArtworkUrl(podcast.coverUrl) != null,
        format = when (mimeType?.substringBefore(';')?.trim()?.lowercase()) {
            "audio/mp4", "audio/m4a", "audio/x-m4a" -> "m4a"
            "audio/aac", "audio/aacp", "audio/vnd.dlna.adts" -> "aac"
            "audio/ogg", "application/ogg" -> "ogg"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/mpeg", "audio/mp3" -> "mp3"
            else -> audioUrl.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
                .takeIf { it in setOf("m4a", "mp4", "aac", "ogg", "oga", "opus", "flac", "wav") } ?: "mp3"
        },
        status = "available",
        podcast = PodcastTrackInfo(podcast.id, podcastArtworkUrl(podcast.coverUrl).orEmpty(), resumePositionMs),
    )
}

data class PodcastFavoriteRequest(
    val favorite: Boolean = true,
    val loved: Boolean = true,
)

data class PodcastFavoriteResponse(
    @SerializedName("episode_id") val episodeId: String = "",
    val favorite: Boolean = false,
    val loved: Boolean = false,
)

data class PodcastFavoriteIdsResponse(
    val ids: List<String> = emptyList(),
)

data class PodcastDetail(
    val podcast: PodcastSummary,
    val episodes: List<PodcastEpisode> = emptyList(),
)

data class PodcastAddResult(val podcast: PodcastSummary?, val status: String?)

data class PodcastSubscribeRequest(@SerializedName("feed_url") val feedUrl: String,
    @SerializedName("itunes_id") val itunesId: String? = null)

data class PodcastDirectoryResult(
    @SerializedName("itunes_id") val itunesId: String?, val title: String, val author: String,
    @SerializedName("feed_url") val feedUrl: String, @SerializedName("artwork_url") val artworkUrl: String,
    val genres: List<String>, val explicit: Boolean, val followed: Boolean,
    @SerializedName("catalog_podcast_id") val catalogPodcastId: String?,
    @SerializedName("artwork_key") val artworkKey: String? = null,
)
data class PodcastDirectoryPage(val results: List<PodcastDirectoryResult>, val regions: List<String>,
    @SerializedName("failed_regions") val failedRegions: List<PodcastDirectoryFailure>,
    @SerializedName("explicit_hidden") val explicitHidden: Int)
data class PodcastDirectoryFailure(val region: String, val code: String)
data class PodcastFeedPreview(val title: String, val author: String, val description: String,
    @SerializedName("episode_count") val episodeCount: Int,
    @SerializedName("latest_episodes") val latestEpisodes: List<PodcastPreviewEpisode>,
    @SerializedName("catalog_podcast_id") val catalogPodcastId: String?, val followed: Boolean)
data class PodcastPreviewEpisode(val title: String, @SerializedName("pub_date") val pubDate: String?)

data class EpisodeProgress(
    @SerializedName("episode_id") val episodeId: String,
    val version: Long = 0,
    @SerializedName("session_id") val sessionId: String = "",
    @SerializedName("device_id") val deviceId: String = "",
    val sequence: Long = 0,
    @SerializedName("position_seconds") val positionSeconds: Long = 0,
    @SerializedName("duration_seconds") val durationSeconds: Long = 0,
    val completed: Boolean = false,
)
data class PodcastProgressUpdate(
    @SerializedName("session_id") val sessionId: String,
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("base_version") val baseVersion: Long,
    val sequence: Long,
    @SerializedName("position_seconds") val positionSeconds: Long,
    @SerializedName("duration_seconds") val durationSeconds: Long,
    val event: String,
    val intent: String? = null,
)

data class PodcastResumeMode(@SerializedName("resume_mode") val resumeMode: String)

data class PodcastPlaybackSettings(
    @SerializedName("user_id") val userId: String,
    @SerializedName("auto_cache_current") val autoCacheCurrent: Boolean = true,
    @SerializedName("prefetch_next") val prefetchNext: Boolean = false,
    @SerializedName("network_policy") val networkPolicy: String = "wifi",
    val version: Int = 1,
)

data class PodcastPlaybackSettingsUpdate(
    val version: Int,
    @SerializedName("auto_cache_current") val autoCacheCurrent: Boolean,
    @SerializedName("prefetch_next") val prefetchNext: Boolean,
    @SerializedName("network_policy") val networkPolicy: String,
)


data class PodcastSaveResult(val id: String, val saved: Boolean, val reused: Boolean = false, val status: String = "")

data class PodcastQueueItem(
    @SerializedName("episode_id") val episodeId: String = "",
    val origin: String = "manual",
    @SerializedName("added_at") val addedAt: String = "",
)

data class PodcastQueueSnapshot(
    val version: Int = 0,
    @SerializedName("device_id") val deviceId: String = "",
    val items: List<PodcastQueueItem> = emptyList(),
    @SerializedName("updated_at") val updatedAt: String? = null,
    /** `queue_full` when a new-episode batch was not added because the queue is at the cap. */
    val notice: String? = null,
)

data class PodcastQueueWriteItem(
    @SerializedName("episode_id") val episodeId: String,
    val origin: String = "manual",
    @SerializedName("added_at") val addedAt: String? = null,
)

data class PodcastQueueUpdate(
    val version: Int,
    @SerializedName("device_id") val deviceId: String,
    val items: List<PodcastQueueWriteItem>,
)

fun PodcastQueueUpdate.writeBody(includeAddedAt: Boolean = true): com.google.gson.JsonObject =
    com.google.gson.JsonObject().apply {
        addProperty("version", version)
        addProperty("device_id", deviceId)
        add(
            "items",
            com.google.gson.JsonArray().apply {
                for (item in items) {
                    add(
                        com.google.gson.JsonObject().apply {
                            addProperty("episode_id", item.episodeId)
                            addProperty("origin", item.origin)
                            if (includeAddedAt && !item.addedAt.isNullOrBlank()) {
                                addProperty("added_at", item.addedAt)
                            }
                        },
                    )
                }
            },
        )
    }

data class PodcastShowQueuePreference(
    val action: String = "queue_last",
    @SerializedName("auto_limit") val autoLimit: Int = 3,
    val order: String = "follow",
    @SerializedName("skip_completed") val skipCompleted: Boolean = true,
    @SerializedName("auto_continue") val autoContinue: Boolean = true,
)

/** Account default (`auto_continue`) plus per-show overrides. Read before every write. */
data class PodcastQueuePreferences(
    @SerializedName("default_action") val defaultAction: String = "queue_last",
    @SerializedName("auto_limit") val autoLimit: Int = 3,
    @SerializedName("auto_continue") val autoContinue: Boolean = true,
    val shows: Map<String, PodcastShowQueuePreference>? = emptyMap(),
)

data class PodcastQueueConflictEnvelope(val detail: PodcastQueueConflictDetail = PodcastQueueConflictDetail())

data class PodcastQueueConflictDetail(
    val code: String = "",
    val current: PodcastQueueSnapshot = PodcastQueueSnapshot(),
)

data class PodcastDownloadTaskItem(
    @SerializedName("episode_id") val episodeId: String = "",
    @SerializedName("podcast_id") val podcastId: String = "",
    @SerializedName("episode_title") val episodeTitle: String = "",
    @SerializedName("podcast_title") val podcastTitle: String = "",
    val status: String = "",
    @SerializedName("progress_pct") val progressPct: Double? = null,
    @SerializedName("downloaded_human") val downloadedHuman: String? = null,
    @SerializedName("total_human") val totalHuman: String? = null,
    @SerializedName("speed_human") val speedHuman: String? = null,
    @SerializedName("slow_mode") val slowMode: Boolean = false,
    val attempt: Int? = null,
    @SerializedName("max_retries") val maxRetries: Int? = null,
    val error: String? = null,
)

data class PodcastDownloadQueueInfo(
    @SerializedName("active_count") val activeCount: Int = 0,
    @SerializedName("queued_count") val queuedCount: Int = 0,
    @SerializedName("failed_count") val failedCount: Int = 0,
    @SerializedName("total_pending") val totalPending: Int = 0,
    val downloading: List<PodcastDownloadTaskItem> = emptyList(),
    val queued: List<PodcastDownloadTaskItem> = emptyList(),
    @SerializedName("recent_completed") val recentCompleted: List<PodcastDownloadTaskItem> = emptyList(),
    val failed: List<PodcastDownloadTaskItem> = emptyList(),
)

data class PodcastRetryFailedResult(
    val status: String = "ok",
    @SerializedName("retried_count") val retriedCount: Int = 0,
)
