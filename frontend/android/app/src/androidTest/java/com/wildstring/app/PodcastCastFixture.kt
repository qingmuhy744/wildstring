package com.wildstring.app

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.wildstring.app.data.*
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

internal class PodcastCastFixture(private val bookPositionMs: Long = 2_000L) : Dispatcher(), AutoCloseable {
    private val gson = Gson()
    private val server = MockWebServer()
    private val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
    val show = PodcastSummary("studio", "声音档案", author = "山野录音室", feedUrl = "https://example.invalid/rss")
    val episodes = listOf("清晨的海岸", "林间的回声").mapIndexed { index, title ->
        PodcastEpisode("episode-$index", show.id, "guid-$index", title, audioUrl = "https://example.invalid/$index.mp3",
            description = "沿着山路收录风声、树梢的鸟鸣和溪水流过岩石的声音。", durationSeconds = 12,
            positionSeconds = if (index == 1) 3 else 0)
    }
    val tracks = episodes.map { it.toTrack(show) }
    private val node = CastNode(id = "node", name = "家庭投放桥", online = true)
    val speaker = CastDevice(targetId = "node:speaker", nodeId = node.id, id = "speaker", protocol = "dlna", name = "客厅音箱",
        capabilities = CastCapabilities(canSeek = true, canPause = true, canMute = true, canSetVolume = true))
    @Volatile var playback = CastPlaybackState(nodeId = node.id, deviceId = speaker.id, targetId = speaker.targetId,
        volume = 38, muted = false, durationMs = 12_000)
    val commands = CopyOnWriteArrayList<CastCommandRequest>()
    val bookPositions = CopyOnWriteArrayList<Long>()
    val writes = CopyOnWriteArrayList<Pair<String, PodcastProgressUpdate>>()
    val address: String
    @Volatile var denyCompletion = false
    @Volatile var queueWrites = 0
    @Volatile var nextBookmark = 0L

    init {
        server.dispatcher = this
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        address = server.url("/").toString()
    }

    var speech: ((RecordedRequest) -> MockResponse?)? = null

    override fun dispatch(request: RecordedRequest): MockResponse {
        fun json(body: Any) = MockResponse().setHeader("Content-Type", "application/json").setBody(gson.toJson(body))
        speech?.invoke(request)?.let { return it }
        val path = request.requestUrl!!.encodedPath
        return when {
            path.endsWith("/auth/status") -> json(AuthStatus(true, request.getHeader("Cookie") != null, Account("cast-user", "cast")))
            path.endsWith("/auth/login") -> json(emptyMap<String, String>()).setHeader("Set-Cookie", "wildstring_session=test; Path=/; Max-Age=3600")
            path.endsWith("/albums") || path.endsWith("/tracks") -> json(Page<Track>(emptyList(), 0, 50, 0))
            path.endsWith("/cast/devices") -> json(CastSnapshot(listOf(node), listOf(speaker), mapOf(speaker.targetId to playback)))
            path.endsWith("/events") -> MockResponse().setHeader("Content-Type", "text/event-stream").setBody(": ping\n\n")
            path.endsWith("/cast/commands") -> {
                val command = gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                playback = when (command.action) {
                    "play_queue" -> playback.copy(trackId = command.trackIds!![command.startIndex!!], queueIndex = command.startIndex,
                        positionMs = command.positionMs ?: 0L, state = "playing", stopReason = null)
                    "seek" -> playback.copy(positionMs = command.positionMs!!)
                    "pause" -> playback.copy(state = "paused")
                    "resume" -> playback.copy(state = "playing")
                    "stop" -> playback.copy(state = "stopped", queueIndex = null)
                    else -> playback
                }
                commands.add(command)
                json(CastCommandResponse(true, commands.size.toLong()))
            }
            path.endsWith("/books/cast_book/audiobook") -> json(BookAudioManifest(12_000L, listOf(
                BookAudioChapter(0, 0, 0L, 6_000L, title = "第一章 · 山路"),
                BookAudioChapter(1, 0, 6_000L, 12_000L, title = "第二章 · 松林"),
            )))
            path.endsWith("/books/cast_book/audiobook/transcripts/search") ->
                json(BookSearchResult(listOf(BookTranscriptHit(1, 1.25, "松林里有鸟鸣。", "semantic")), semanticAvailable = true))
            path.endsWith("/books/cast_book/audiobook/transcripts/0") ||
                path.endsWith("/books/cast_book/audiobook/transcripts/1") ->
                json(BookTranscript(false, false, false, null, listOf(
                    ServerTranscriptSegment(1.25, 5.0, text = if (path.endsWith("/0")) "沿山路往北走。" else "松林里有鸟鸣。"),
                )))
            path.endsWith("/books/cast_book/listening-progress") -> {
                if (request.method == "PUT") {
                    val body = gson.fromJson(request.body.readUtf8(), com.google.gson.JsonObject::class.java)
                    bookPositions.add(body["chapter_position_ms"].asLong)
                }
                json(BookCheckpoint(chapter = 0, position = bookPositionMs, version = 1))
            }
            path.endsWith("/resume-mode") -> json(PodcastResumeMode("auto"))
            path.endsWith("/podcasts") -> json(listOf(show))
            path.endsWith("/podcasts/${show.id}") -> json(PodcastDetail(show, episodes))
            path.endsWith("/stream") -> audioStreamFixture(request, audio, "audio/mpeg", "\"podcast-cast\"")
            path.endsWith("/podcasts/queue") -> {
                if (request.method == "PUT") queueWrites++
                json(PodcastQueueSnapshot(version = 1 + queueWrites,
                    items = if (queueWrites == 0) listOf(PodcastQueueItem("episode-0")) else emptyList()))
            }
            path.endsWith("/progress") -> {
                val id = path.substringBeforeLast('/').substringAfterLast('/')
                if (request.method == "PUT") writes.add(id to gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java))
                val write = writes.lastOrNull { it.first == id }?.second
                when {
                    write?.event == "ended" && denyCompletion -> json(mapOf("detail" to mapOf("current" to
                        EpisodeProgress(id, 20, "other", "tablet", 1, 5, 12)))).setResponseCode(409)
                    write != null -> json(EpisodeProgress(id, writes.size.toLong(), write.sessionId,
                        write.deviceId, write.sequence, write.positionSeconds, write.durationSeconds, write.event == "ended"))
                    id == "episode-1" && nextBookmark > 0L -> json(EpisodeProgress(id, 2, "prior", "tablet", 1, nextBookmark, 12))
                    else -> json(EpisodeProgress(id))
                }
            }
            path.endsWith("/transcript") -> json(EpisodeTranscriptResponse())
            path.contains("/podcasts/episodes/") -> json(episodes.first { path.endsWith("/${it.id}") })
            else -> MockResponse().setResponseCode(404)
        }
    }

    override fun close() = server.close()
}
