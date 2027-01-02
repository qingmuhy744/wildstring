package com.wildstring.app

import android.app.Application
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.cast.ActiveCastTarget
import com.wildstring.app.cast.CastCoordinator
import com.wildstring.app.cast.CastQueue
import com.wildstring.app.cast.CastUiState
import com.wildstring.app.cast.DlnaDevice
import com.wildstring.app.cast.ProxySource
import com.wildstring.app.data.*
import com.wildstring.app.playback.CastSessionBinding
import com.wildstring.app.playback.CastSessionPlayer
import com.wildstring.app.playback.castPodcastCheckpoints
import com.wildstring.app.playback.pauseIfDue
import com.wildstring.app.playback.SleepTimer
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.albumCount
import com.wildstring.app.ui.albumDraftTarget
import com.wildstring.app.ui.authorizedFor
import com.wildstring.app.ui.refreshRevertedTrackAssets
import com.wildstring.app.ui.showBookMiniPlayer
import coil.memory.MemoryCache
import java.net.InetAddress
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class,
    instrumentedPackages = ["com.wildstring.app.data.SessionStore"],
    shadows = [PodcastProgressNetworkTest.MemorySessionKey::class])
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
class ClientAuditNetworkTest {
    @Test fun temporaryScopeDoesNotLeakIntoUploadsBooksOrPersonalPlaylists() = Fixture().use { fixture ->
        runBlocking {
            val repository = fixture.repository
            val owner = RequestOwner(repository.session.cacheScope())
            val part = MultipartBody.Part.createFormData("file", "sample.txt", "example".toRequestBody())
            val empty = """{"items":[],"total":0,"limit":50,"offset":0}"""
            fixture.respond { request ->
                when {
                    request.method == "POST" -> json("""{"status":"pending","submission_id":"item"}""").setResponseCode(202)
                    request.method == "DELETE" -> MockResponse().setResponseCode(204)
                    request.requestUrl!!.encodedPath.endsWith("/tracks/queued") -> json("""{"id":"queued","title":"Q","library_id":"family","artists":[]}""")
                    else -> json(empty)
                }
            }
            repository.selectLibrary("jazz")
            repository.tracks()
            assertEquals("jazz", fixture.server.takeRequest().getHeader("X-Wildstring-Library"))
            val api = repository.api()
            api.homeRecommendations()
            assertNull(fixture.server.takeRequest().getHeader("X-Wildstring-Library"))
            repository.daily()
            assertNull(fixture.server.takeRequest().getHeader("X-Wildstring-Library"))
            api.existingDaily(owner, "family")
            assertEquals("family", fixture.server.takeRequest().getHeader("X-Wildstring-Library"))
            api.track(repository.url("api", "v1", "tracks", "queued"))
            assertNull(fixture.server.takeRequest().getHeader("X-Wildstring-Library"))
            api.objectGet(repository.managementUrl("family", "metadata", "albums"))
            val management = fixture.server.takeRequest()
            assertEquals("family", management.requestUrl!!.queryParameter("library_id"))
            assertNull(management.getHeader("X-Wildstring-Library"))
            api.missingTracks("favorites-audit", 0, owner)
            val favorites = fixture.server.takeRequest()
            assertNull(favorites.getHeader("X-Wildstring-Library"))
            assertEquals("favorites-audit", favorites.requestUrl!!.queryParameter("playlist_id"))
            for (playlistId in listOf(null, "playlist", "favorites-audit")) {
                assertEquals(204, api.removeMissingTrack("73", playlistId, owner).code())
                val removal = fixture.server.takeRequest()
                assertEquals("DELETE", removal.method)
                assertEquals("/api/v1/missing-tracks/73" + (playlistId?.let { "?playlist_id=$it" } ?: ""), removal.path)
                assertNull(removal.getHeader("X-Wildstring-Library"))
            }
            assertEquals("pending", api.uploadMusic("family", part, owner).text("status"))
            val music = fixture.server.takeRequest()
            assertEquals("/api/v1/manage/library/upload", music.requestUrl!!.encodedPath)
            assertEquals("family", music.requestUrl!!.queryParameter("library_id"))
            assertNull(music.getHeader("X-Wildstring-Library"))
            assertEquals("item", api.uploadEbook("fiction".toRequestBody(), part, owner).text("submission_id"))
            val book = fixture.server.takeRequest()
            assertEquals("/api/v1/books", book.requestUrl!!.encodedPath)
            assertNull(book.getHeader("X-Wildstring-Library"))
            val form = book.body.readUtf8()
            assertTrue(form.contains("name=\"library_id\"") && form.contains("fiction"))
            repository.selectLibrary(null)
            repository.tracks()
            assertNull(fixture.server.takeRequest().getHeader("X-Wildstring-Library"))
        }
    }

    @Test fun onlyAlbumRequestsFoldEditionsForBrowsingAndQueuePages() = Fixture().use { fixture ->
        val live = Track("live", "Live", listOf("A"), "Album", 180000, loved = true)
        val primary = live.copy(id = "studio", loved = false, alternates = listOf(live))
        fixture.repository.rememberPlaybackTrack(live.copy(loved = false))
        fixture.respond { request ->
            val url = request.requestUrl!!
            val tracks = if (url.queryParameter("fold_editions") == "1") listOf(primary) else emptyList()
            json(fixture.gson.toJson(Page(tracks, tracks.size, url.queryParameter("limit")!!.toInt(), 0)))
        }
        runBlocking {
            val album = CatalogQuery(kind = "tracks", collection = "albums", collectionId = "a")
            for (query in listOf(album, album.copy(collection = "artists", collectionId = "b", albumFilter = "a"),
                CatalogQuery(kind = "tracks", albumFilter = "a"))) {
                val row = fixture.repository.catalog(query).tracks.single()
                assertFalse(row.loved)
                assertTrue(row.alternates.single().loved)
                assertTrue(fixture.repository.knownTracks.getValue(live.id).loved)
                fixture.repository.collectionTracks(query)
                for (limit in listOf("50", "200")) {
                    val url = fixture.server.takeRequest().requestUrl!!
                    assertEquals(limit, url.queryParameter("limit"))
                    assertEquals("1", url.queryParameter("fold_editions"))
                    if (query.albumFilter != null) assertEquals("a", url.queryParameter("album_id"))
                }
            }
            for (collection in listOf(null, "artists", "playlists")) {
                fixture.repository.tracks(collection = collection, collectionId = collection?.let { "b" })
                assertNull(fixture.server.takeRequest().requestUrl!!.queryParameter("fold_editions"))
            }
        }
    }

    @Test fun dailyScopeAlbumCountDraftIdentityAndConflictCodes() = Fixture().use { fixture ->
        val track = Track("a", "A", emptyList(), null, 20L, libraryId = "a")
        val daily = DailyRecommendations(items = listOf(RecommendationItem(track), RecommendationItem(track.copy(libraryId = "b"))))
        val state = MusicState(librariesSupported = true, libraries = listOf(MusicLibrary("a", "A", displayed = true), MusicLibrary("b", "B", displayed = false)), total = 2, albumFilter = "alpha")
        assertEquals(listOf(track), daily.authorizedFor(state).items.map { it.track })
        assertTrue(daily.authorizedFor(state.copy(libraries = emptyList())).items.isEmpty())
        val album = Album("alpha", "Album", listOf("Artist"), 7, null, libraryId = "a")
        assertEquals(2, state.albumCount(album))
        assertEquals(7, state.copy(albumFilter = null).albumCount(album))
        assertEquals(2, state.copy(albumFilter = null, collection = "albums", hasContent = true).albumCount(album))
        val before = jsonBody("album_title" to "Album", "album_id" to "alpha", "artists" to jsonStrings(listOf("A", "B")))
        val payload = jsonBody("album_id" to "beta")
        assertEquals("Album · A / B · alpha", albumDraftTarget(before, payload))
        before.remove("album_id")
        assertEquals("Album · A / B · beta", albumDraftTarget(before, payload))
        val requested = AtomicReference<String>()
        fixture.respond { request ->
            requested.set(request.path)
            if (request.method == "GET") json(fixture.gson.toJson(album))
            else json("""{"detail":"library_migration_busy"}""").setResponseCode(409)
        }
        runBlocking {
            fixture.repository.albumDetail("alpha")
            assertEquals("/api/v1/albums/alpha?include_unavailable=true", requested.get())
            val failure = runCatching { fixture.repository.saveAlbumDescription(album, "draft") }.exceptionOrNull() as retrofit2.HttpException
            assertEquals("/api/v1/manage/metadata/albums?library_id=a", requested.get())
            assertFalse(failure.isAlbumMetadataConflict())
            assertEquals(AppLanguage.string(R.string.books_migration_busy), friendlyError(failure))
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun resumeWarningsKeepPlayingAndSleepPausesRemoteWithoutReplayingQueue() = Fixture().use { fixture ->
        runBlocking {
            val track = Track("a", "A", emptyList(), null, 120_000L)
            val commands = Channel<String>(Channel.UNLIMITED)
            val warning = AtomicReference("")
            fixture.respond { request ->
                val action = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java).action
                commands.trySend(action)
                if (action == "resume") json("""{"detail":"${warning.get()}"}""").setResponseCode(502)
                else json("""{"ok":true}""")
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.selectBridgeDevice(device, listOf(track), 0, 0L).join()
                assertEquals("play_queue", commands.receive())
                cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(device),
                    mapOf(device.targetId to remote.copy(trackId = "a", state = "playing"))))
                for (code in listOf("dlna_initial_seek_timeout", "dlna_initial_seek_failed")) {
                    warning.set(code)
                    cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(device),
                        mapOf(device.targetId to remote.copy(trackId = "a", positionMs = 2_000L))))
                    cast.setPlaying(true, listOf(track), 0, 0L)
                    assertEquals("resume", withTimeout(5000) { commands.receive() })
                    withTimeout(5000) { cast.state.first { !it.busy && it.errorCode == code } }
                    assertEquals("playing", cast.state.value.activeState?.state)
                    withContext(Dispatchers.Main) {
                        val local = ExoPlayer.Builder(fixture.context).build()
                        try {
                            val sleep = SleepTimer()
                            sleep.minutes(1)
                            val deadline = checkNotNull(sleep.state.value.deadline)
                            sleep.pauseIfDue(deadline - 1, local, cast)
                            assertNotNull(sleep.state.value.deadline)
                            sleep.pauseIfDue(deadline, local, cast)
                            assertNull(sleep.state.value.deadline)
                        } finally { local.release() }
                    }
                    assertEquals("pause", withTimeout(5000) { commands.receive() })
                    withTimeout(5000) { cast.state.first { !it.busy } }
                }
                assertTrue(commands.tryReceive().isFailure)
            } finally { cast.close() }
        }
    }

    @Test fun onlyDevices404IsAnEmptySnapshotAndKeepsDirectOutput() = Fixture().use { fixture ->
        runBlocking {
            val status = AtomicInteger(404)
            fixture.respond { request ->
                MockResponse().setResponseCode(if (request.path == "/api/v1/cast/devices") status.get() else 404)
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.applyLocalDiscovery(listOf(lanSpeaker))
                cast.refreshBridge()
                val state = cast.state.value
                assertTrue(state.loaded)
                assertTrue(state.bridgeDevices.isEmpty())
                assertEquals(listOf(lanSpeaker), state.directDevices)
                assertNull(state.error)
                val command = CastCommandRequest("unknown", "unknown", "stop")
                val failure = runCatching { fixture.repository.sendCastCommand(command) }.exceptionOrNull()
                assertEquals(404, (failure as? retrofit2.HttpException)?.code())
                val missingNodes = runCatching { fixture.repository.castNodes() }.exceptionOrNull()
                assertEquals(404, (missingNodes as? retrofit2.HttpException)?.code())
                status.set(500)
                cast.refreshBridge()
                assertEquals("bridge_failed", cast.state.value.errorCode)
                status.set(404)
                cast.refreshBridge()
                assertNull(cast.state.value.errorCode)
            } finally {
                cast.close()
            }
        }
    }

    @Test fun podcastCheckpointsRequireExplicitEndReasonFromOurQueue() = runBlocking {
        val episode = Track("podcast_ep_short", "Short", listOf("Show"), null, 12_000)
        val playing = remote.copy(state = "playing", trackId = episode.id, positionMs = 4_000)
        val active = CastUiState(activeTarget = ActiveCastTarget.Bridge(device), activeState = playing,
            activeQueue = CastQueue(listOf(episode), 0))
        fun report(state: String, position: Long = 0L) =
            active.copy(activeState = playing.copy(state = state, positionMs = position))
        val checkpoints = flowOf(
            active.copy(activeQueue = null), active, report("buffering"), active.copy(activeState = null),
            active.copy(activeState = playing.copy(volume = 75)), report("paused", 5_000), report("paused", 7_000),
            report("stopped"), report("playing", 9_000), report("stopped", 12_000),
            report("playing", 10_000), active.copy(activeState = playing.copy(state = "stopped", stopReason = "ended")),
            CastUiState(),
        ).castPodcastCheckpoints().toList()
        assertEquals(listOf("progress", "pause", "seek", "progress", "progress", "progress", "progress", "ended"), checkpoints.map { it.event })
        assertEquals(listOf(false, true, true, true, false, true, false, true), checkpoints.map { it.force })
        assertEquals(listOf(4_000L, 5_000L, 7_000L, 7_000L, 9_000L, 12_000L, 10_000L, 12_000L), checkpoints.map { it.positionMs })
        assertTrue(checkpoints.all { it.episodeId == "short" && it.durationMs == 12_000L })
    }

    @Test fun podcastHandoffRetainsDuplicateEntryAndUsesAuthenticatedEpisodeStream() = Fixture().use { fixture ->
        runBlocking {
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val bookmark = AtomicReference(EpisodeProgress("episode", 7, "other", "tablet", 1, 23, 90))
            fixture.respond { request ->
                when {
                    request.path?.endsWith("/resume-mode") == true -> json("""{"resume_mode":"auto"}""")
                    request.path?.endsWith("/progress") == true -> {
                        if (request.method == "PUT") {
                            val write = fixture.gson.fromJson(request.body.readUtf8(), PodcastProgressUpdate::class.java)
                            return@respond json(fixture.gson.toJson(EpisodeProgress("episode", write.baseVersion + 1, write.sessionId,
                                write.deviceId, write.sequence, write.positionSeconds, write.durationSeconds)))
                        }
                        json(fixture.gson.toJson(bookmark.get()))
                    }
                    else -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                }
            }
            val song = Track("song", "Song", listOf("Artist"), null, 10_000)
            val episode = PodcastEpisode("episode", "show", "guid", "Episode", audioUrl = "https://example.invalid/episode",
                durationSeconds = 90, positionSeconds = 6).toTrack(PodcastSummary("show", "Show", feedUrl = "https://example.invalid"))
                .copy(hasCover = true, format = "opus")
            val queue = listOf(episode, song, episode)
            val entries = listOf("a", "b", "c")
            val progress = PodcastProgress(fixture.context, fixture.repository)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, progress) {}
            try {
                val m4a = PodcastEpisode("episode", "show", "guid", "Episode", audioUrl = "https://example.invalid/A.M4A?x=.mp3")
                    .toTrack(PodcastSummary("show", "Show", feedUrl = "https://example.invalid"))
                val audio = cast.proxySourceFor(m4a, lanSpeaker) as ProxySource.UpstreamTrack
                assertEquals("audio/mp4", audio.mimeType)
                assertTrue(audio.dlnaFeatures.contains("AAC_ISO_320"))
                val source = cast.proxySourceFor(episode, lanSpeaker) as ProxySource.UpstreamTrack
                assertTrue(source.streamUrl.startsWith(fixture.server.url("/api/v1/podcasts/episodes/episode/stream").toString() + "?proxy=1&cache=1"))
                assertFalse(source.streamUrl.contains("format="))
                assertFalse(source.streamUrl.contains("bitrate_kbps"))
                assertEquals(fixture.server.url("/api/v1/podcasts/show/cover").toString(), source.coverUrl)
                assertEquals(fixture.repository.session.cacheScope(), source.requestOwner)
                cast.selectBridgeDevice(device, queue, 2, 6_000L, entries).join()
                val command = withTimeout(5_000) { commands.receive() }
                assertEquals(listOf("podcast_ep_episode", "song", "podcast_ep_episode"), command.trackIds)
                assertEquals(2, command.startIndex)
                assertEquals(23_000L, command.positionMs)
                assertTrue(progress.owns("episode"))
                val playback = remote.copy(state = "playing", trackId = episode.id, queueIndex = 2, positionMs = 18_000)
                cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(device), mapOf(device.targetId to playback)))
                assertEquals(episode, cast.state.value.displayedTrack(song))
                val paused = playback.copy(state = "paused")
                cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(device), mapOf(device.targetId to paused)))
                bookmark.set(EpisodeProgress("episode", 9, "other-new", "tablet", 2, 11, 90))
                cast.setPlaying(true, queue, 2, 0L, entries)
                val resumed = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", resumed.action)
                assertEquals(11_000L, resumed.positionMs)
                withTimeout(5_000) { cast.state.first { !it.busy } }
                cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(device), mapOf(device.targetId to playback)))
                val stopped = playback.copy(state = "stopped", positionMs = 0, queueIndex = null)
                cast.applyBridgeSnapshot(CastSnapshot(listOf(node), listOf(device), mapOf(device.targetId to stopped)))
                assertEquals("stopped", cast.state.value.activeState?.state)
                var restored: Pair<CastQueue, Long>? = null
                cast.selectLocalWithQueue({ CastQueue.fromLocal(queue, 0, entries) }) { selected, position ->
                    restored = selected to position
                }.join()
                assertEquals(CastQueue(queue, 2, entries) to 18_000L, restored)
                assertEquals("stop", withTimeout(5_000) { commands.receive() }.action)
            } finally {
                cast.close()
            }
        }
    }

    @Test fun sseFirstOpenAndReconnectReloadDevicesAndSessionsWithoutAnEvent() = Fixture().use { fixture ->
        runBlocking {
            val snapshots = AtomicInteger()
            val opens = AtomicInteger()
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/events" -> MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody(": heartbeat\n\n")
                        .setBodyDelay(if (opens.incrementAndGet() == 1) 1 else 0, java.util.concurrent.TimeUnit.SECONDS)
                    "/api/v1/cast/devices" -> {
                        val count = snapshots.incrementAndGet()
                        json(fixture.gson.toJson(CastSnapshot(
                            nodes = listOf(node),
                            devices = listOf(device.copy(name = "Speaker $count")),
                            states = mapOf(device.targetId to remote.copy(positionMs = 1_000L * count)),
                        )))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                withContext(Dispatchers.Main) { cast.onSessionActive(true) }
                val firstOpen = withTimeout(8_000) {
                    cast.state.first { it.bridgeDevices.singleOrNull()?.name == "Speaker 2" }
                }
                assertEquals(2_000L, firstOpen.states[device.targetId]?.positionMs)
                assertEquals(1, opens.get())
                val reconnected = withTimeout(8_000) {
                    cast.state.first { it.bridgeDevices.singleOrNull()?.name == "Speaker 3" }
                }
                assertEquals(3_000L, reconnected.states[device.targetId]?.positionMs)
            } finally {
                cast.close()
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun mediaSessionPlayerForwardsTransportAndKeepsLocalEnginePaused() = Fixture().use { fixture ->
        runBlocking {
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(
                        listOf(node), listOf(device), mapOf(device.targetId to remote),
                    )))
                    "/api/v1/cast/commands" -> {
                        commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, CoroutineScope(coroutineContext + Dispatchers.Main)) {}
            val binding = CastSessionBinding().also { it.coordinator.value = cast }
            val tracks = listOf(Track("first", "First", listOf("Artist"), null, 8_000), Track("second", "Second", listOf("Artist"), null, 8_000))
            var systemRequest = true
            val local = withContext(Dispatchers.Main) {
                ExoPlayer.Builder(fixture.context).build().apply {
                    setMediaItems(tracks.map { track ->
                        MediaItem.Builder().setMediaId(track.id).setUri("https://example.test/${track.id}")
                            .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                                putString("track_id", track.id)
                            }).build()).build()
                    })
                }
            }
            try {
                cast.refreshBridge()
                val selected = cast.selectBridgeDevice(device, tracks, 0, 0)
                suspend fun assertCommand(action: String, position: Long? = null): CastCommandRequest {
                    val command = withTimeout(5_000) { commands.receive() }
                    assertEquals(device.id, command.deviceId)
                    assertEquals(action, command.action)
                    if (position != null) assertEquals(position, command.positionMs)
                    return command
                }
                assertCommand("play_queue")
                selected.join()
                val player = withContext(Dispatchers.Main) {
                    CastSessionPlayer(local, binding, { systemRequest }) { id -> tracks.firstOrNull { it.id == id } }
                }
                withContext(Dispatchers.Main) {
                    player.updateCastState(cast.state.value)
                    val advertised = checkNotNull(player.remoteCommands())
                    assertTrue(advertised.contains(Player.COMMAND_STOP))
                    assertTrue(advertised.contains(Player.COMMAND_SEEK_TO_MEDIA_ITEM))
                    assertFalse(advertised.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
                    assertFalse(advertised.contains(Player.COMMAND_SET_REPEAT_MODE))
                    assertFalse(advertised.contains(Player.COMMAND_SET_SPEED_AND_PITCH))
                    player.play()
                }
                assertCommand("resume")
                withContext(Dispatchers.Main) { player.pause() }
                assertCommand("pause")
                withContext(Dispatchers.Main) { player.seekTo(2_000) }
                assertCommand("seek", 2_000)
                withContext(Dispatchers.Main) { player.seekToNextMediaItem() }
                assertCommand("next")
                withContext(Dispatchers.Main) { player.seekToPrevious() }
                assertCommand("previous")
                withContext(Dispatchers.Main) { player.seekTo(1, 1_500L) }
                assertEquals(1, assertCommand("play_queue", 1_500L).startIndex)
                withContext(Dispatchers.Main) { player.stop() }
                assertCommand("stop")
                withContext(Dispatchers.Main) {
                    assertFalse(local.playWhenReady)
                    assertEquals(0, local.currentMediaItemIndex)
                    systemRequest = false
                    player.seekToDefaultPosition(1)
                    assertEquals(1, local.currentMediaItemIndex)
                }
                cast.clearQueue {}.join()
                assertCommand("stop")
                withContext(Dispatchers.Main) {
                    systemRequest = true
                    player.updateCastState(cast.state.value)
                    for (command in listOf(
                        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    )) {
                        assertFalse(player.remoteCommands()!!.contains(command))
                        assertFalse(player.availableCommands.contains(command))
                        assertTrue(cast.seekFromMediaSession(command, 0))
                    }
                }
                cast.step(1)
                cast.step(-1)
                assertNull(withTimeoutOrNull(300) { commands.receive() })
                assertTrue(cast.selectQueueItem(tracks, 0))
                assertCommand("play_queue")
                withTimeout(5_000) { cast.state.first { !it.queueCleared } }
                withContext(Dispatchers.Main) {
                    player.updateCastState(cast.state.value)
                    assertTrue(player.availableCommands.contains(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
                }
            } finally {
                cast.close()
                withContext(Dispatchers.Main) { local.release() }
            }
        }
    }

    @Test fun inAppQueueSelectionKeepsOriginalQueueIndexForDuplicateTracks() = Fixture().use { fixture ->
        runBlocking {
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            fixture.respond { request ->
                commands.trySend(fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java))
                json("""{"ok":true}""")
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                val first = Track("first", "First", listOf("Artist"), null, 10_000L)
                val second = first.copy(id = "second", title = "Second")
                cast.selectBridgeDevice(device, listOf(first, second, first), 0, 0)
                assertEquals(0, withTimeout(5_000) { commands.receive() }.startIndex)
                assertTrue(cast.selectQueueItem(listOf(first, null, second, first), 3))
                val command = withTimeout(5_000) { commands.receive() }
                assertEquals("play_queue", command.action)
                assertEquals(listOf(first.id, second.id, first.id), command.trackIds)
                assertEquals(2, command.startIndex)
                assertEquals(0L, command.positionMs)
            } finally {
                cast.close()
            }
        }
    }

    @Test fun remoteTargetSwitchRequiresStopAndResumesTheLastRemoteTrackWhenOffline() = Fixture().use { fixture ->
        runBlocking {
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val alternate = device.copy(targetId = "other:speaker", nodeId = "other", id = "other-speaker")
            val local = Track("local", "Local", listOf("Artist"), null, 20_000L)
            val remoteTrack = local.copy(id = "remote", title = "Remote")
            val snapshotRequests = AtomicInteger()
            val stopResponse = AtomicInteger(502)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> {
                        val count = snapshotRequests.incrementAndGet()
                        json(fixture.gson.toJson(CastSnapshot(
                            listOf(node.copy(online = count < 3), node.copy(id = "other")),
                            if (count < 3) listOf(device, alternate) else listOf(alternate),
                            if (count < 3) mapOf(device.targetId to remote.copy(trackId = remoteTrack.id, positionMs = 13_000L * count)) else emptyMap(),
                        )))
                    }
                    "/api/v1/tracks/remote" -> json(fixture.gson.toJson(remoteTrack))
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(command)
                        when {
                            command.action == "stop" && stopResponse.get() == 502 ->
                                json("""{"detail":"cast_command_failed"}""").setResponseCode(502)
                            command.action == "stop" && stopResponse.get() == 409 ->
                                json("""{"detail":"cast_node_offline"}""").setResponseCode(409)
                            else -> json("""{"ok":true}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            suspend fun nextCommand() = withTimeout(5_000) { commands.receive() }
            try {
                val initial = cast.selectBridgeDevice(device, listOf(local), 0, 1_000L)
                assertEquals("play_queue", nextCommand().action)
                initial.join()
                cast.refreshBridge()
                cast.selectBridgeDevice(alternate, listOf(local), 0, 1_000L)
                assertEquals("stop", nextCommand().action)
                val failure = withTimeout(5_000) { cast.state.first { !it.busy && it.errorCode == "command_failed" } }
                assertEquals(device.targetId, failure.activeTarget?.targetKey)
                assertTrue(commands.tryReceive().isFailure)

                stopResponse.set(409)
                cast.selectBridgeDevice(alternate, listOf(local), 0, 1_000L)
                assertEquals(device.id, nextCommand().deviceId)
                val recovered = nextCommand()
                assertEquals("play_queue", recovered.action)
                assertEquals(alternate.id, recovered.deviceId)
                assertEquals(listOf(remoteTrack.id), recovered.trackIds)
                assertEquals(13_000L, recovered.positionMs)

                val backToFirst = cast.selectBridgeDevice(device, listOf(local), 0, 1_000L)
                assertEquals(alternate.id, nextCommand().deviceId)
                assertEquals(device.id, nextCommand().deviceId)
                backToFirst.join()
                cast.refreshBridge(silent = true)
                cast.refreshBridge(silent = true)
                assertEquals("device_offline", cast.state.value.errorCode)
                cast.selectBridgeDevice(alternate, listOf(local), 0, 1_000L)
                val recoveredFromSnapshot = nextCommand()
                assertEquals("play_queue", recoveredFromSnapshot.action)
                assertEquals(alternate.id, recoveredFromSnapshot.deviceId)
                assertEquals(listOf(remoteTrack.id), recoveredFromSnapshot.trackIds)
                assertEquals(26_000L, recoveredFromSnapshot.positionMs)
            } finally {
                cast.close()
            }
        }
    }

    @Test fun failedDestinationRetainsDuplicateOccurrenceAfterSerializedSwitchesAndSnapshotClear() = Fixture().use { fixture ->
        runBlocking {
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val b = device.copy(targetId = "node:b", id = "b")
            val c = device.copy(targetId = "node:c", id = "c")
            val first = Track("first", "First", listOf("Artist"), null, 20_000L)
            val second = first.copy(id = "second", title = "Second")
            val added = first.copy(id = "added", title = "Added")
            val tracks = listOf(first, second, first)
            val live = tracks + added
            val entryIds = listOf("first-1", "second", "first-2", "added")
            val snapshotState = java.util.concurrent.atomic.AtomicReference<CastPlaybackState?>()
            val release = java.util.concurrent.Semaphore(0)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(
                        listOf(node), listOf(device, b, c),
                        snapshotState.get()?.let { mapOf(device.targetId to it) }.orEmpty(),
                    )))
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(command)
                        if (command.action == "stop" && command.deviceId == device.id) {
                            release.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS)
                        }
                        if (command.action == "play_queue" && command.deviceId != device.id) {
                            json("""{"detail":"destination failed"}""").setResponseCode(502)
                        } else json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            suspend fun nextCommand() = withTimeout(5_000) { commands.receive() }
            try {
                cast.refreshBridge()
                cast.selectBridgeDevice(device, tracks, 0, 0, entryIds.take(3)).join()
                assertEquals(0, nextCommand().startIndex)

                snapshotState.set(remote.copy(trackId = "unknown", queueIndex = null, positionMs = 9_000))
                cast.refreshBridge()
                cast.selectBridgeDevice(b, live, 0, 0, entryIds).join()
                assertEquals(device.targetId, cast.state.value.activeTarget?.targetKey)
                assertEquals("command_failed", cast.state.value.errorCode)
                assertTrue(commands.tryReceive().isFailure)

                // The bridge can jump from the first occurrence to the second without a B event.
                snapshotState.set(remote.copy(trackId = first.id, queueIndex = 2, positionMs = 12_000))
                cast.refreshBridge()
                assertEquals(2, cast.state.value.activeQueue?.index)
                snapshotState.set(null)
                cast.refreshBridge()
                assertNull(cast.state.value.activeState)
                assertFalse(device.targetId in cast.state.value.states)

                val switchingToB = cast.selectBridgeDevice(b, live, 0, 0, entryIds)
                assertEquals(device.id, nextCommand().deviceId)
                val switchingToC = cast.selectBridgeDevice(c, live, 0, 0, entryIds)
                assertNull(withTimeoutOrNull(300) { commands.receive() })
                release.release()

                fun assertCaptured(command: CastCommandRequest, target: CastDevice) {
                    assertEquals("play_queue", command.action)
                    assertEquals(target.id, command.deviceId)
                    assertEquals(live.map { it.id }, command.trackIds)
                    assertEquals(2, command.startIndex)
                    assertEquals(12_000L, command.positionMs)
                }
                assertCaptured(nextCommand(), b)
                assertEquals(b.id, nextCommand().deviceId)
                assertCaptured(nextCommand(), c)
                switchingToB.join()
                switchingToC.join()

                val edited = CastQueue(listOf(first, first, added), 0, listOf("first-1", "first-2", "added"))
                var restored: Pair<CastQueue, Long>? = null
                cast.selectLocalWithQueue({ edited }) { queue, position -> restored = queue to position }.join()
                assertEquals(c.id, nextCommand().deviceId)
                assertEquals(edited.copy(index = 1) to 12_000L, restored)
            } finally {
                release.release()
                cast.close()
            }
        }
    }

    @Test fun directHandoffTriesKnownControlUrlAfterDiscoveryOmitsSpeaker() = Fixture().use { fixture ->
        runBlocking {
            val stopCalls = AtomicInteger()
            val disconnected = AtomicBoolean(false)
            fixture.respond { request ->
                if (request.getHeader("SOAPACTION")?.endsWith("#Stop\"") == true) stopCalls.incrementAndGet()
                if (disconnected.get()) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                else MockResponse().setResponseCode(500)
            }
            fun speaker(id: String) = DlnaDevice(
                udn = "uuid:$id", normalizedId = "dlna:$id", friendlyName = id, manufacturer = "", modelName = "", modelDescription = "",
                location = fixture.server.url("/description").toString(), host = "127.0.0.1",
                port = fixture.server.port, avTransportControlUrl = fixture.server.url("/transport").toString(),
                renderingControlUrl = null, connectionManagerUrl = null,
            )
            val first = speaker("first")
            val second = speaker("second")
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.applyLocalDiscovery(listOf(first, second))
                cast.selectDirectDevice(first, emptyList(), 0, 0).join()
                cast.selectDirectDevice(second, emptyList(), 0, 0).join()
                assertEquals(1, stopCalls.get())
                assertEquals("first", cast.state.value.activeTarget?.displayName)
                assertEquals("dlna_failed", cast.state.value.errorCode)

                cast.applyLocalDiscovery(listOf(second))
                cast.selectDirectDevice(second, emptyList(), 0, 0).join()
                assertEquals(2, stopCalls.get())
                assertEquals("first", cast.state.value.activeTarget?.displayName)
                assertEquals("dlna_failed", cast.state.value.errorCode)

                disconnected.set(true)
                cast.selectDirectDevice(second, emptyList(), 0, 0).join()
                assertTrue(stopCalls.get() > 2)
                assertEquals("second", cast.state.value.activeTarget?.displayName)
                assertNull(cast.state.value.errorCode)
            } finally {
                cast.close()
            }
        }
    }

    @Test fun initialDlnaSeekFailureKeepsLivePlaybackBeforeAck() =
        initialDlnaSeekWarning("dlna_initial_seek_failed", R.string.cast_initial_seek_failed, true)

    @Test fun initialDlnaSeekTimeoutKeepsLivePlaybackAfterAck() =
        initialDlnaSeekWarning("dlna_initial_seek_timeout", R.string.cast_initial_seek_timeout, false)

    @Test fun initialDlnaSeekFailurePreservesPlaybackAfterDelayedSnapshot() = Fixture().use { fixture ->
        runBlocking {
            val a = Track("a", "A", emptyList(), null, 200_000)
            val b = a.copy(id = "b", title = "B")
            val old = remote.copy(state = "paused", trackId = a.id, queueIndex = 0, positionMs = 3_000)
            val playRequests = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val releaseAck = Semaphore(0)
            val holdSnapshot = AtomicBoolean(false)
            val snapshotRequested = Channel<Unit>(1)
            val releaseSnapshot = Semaphore(0)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> {
                        if (holdSnapshot.get()) {
                            snapshotRequested.trySend(Unit)
                            releaseSnapshot.tryAcquire(5, TimeUnit.SECONDS)
                        }
                        json(fixture.gson.toJson(CastSnapshot(
                            listOf(node), listOf(device), mapOf(device.targetId to old),
                        )))
                    }
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        if (command.action == "play_queue") {
                            playRequests.trySend(command)
                            releaseAck.tryAcquire(5, TimeUnit.SECONDS)
                            json("""{"detail":"dlna_initial_seek_failed"}""").setResponseCode(502)
                        } else json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.refreshBridge()
                holdSnapshot.set(true)
                val refreshing = launch { cast.refreshBridge() }
                withTimeout(5_000) { snapshotRequested.receive() }
                val start = cast.selectBridgeDevice(device, listOf(a, b), 1, 97_000)
                val play = withTimeout(5_000) { playRequests.receive() }
                assertEquals(1, play.startIndex)
                assertEquals(97_000L, play.positionMs)
                cast.setVolume(45)
                assertEquals(old.copy(volume = 45), cast.state.value.states[device.targetId])
                releaseAck.release()
                start.join()
                assertEquals(b.id, cast.state.value.recoveryState?.trackId)
                releaseSnapshot.release()
                refreshing.join()
                val result = cast.state.value
                assertEquals(b.id, result.activeState?.trackId)
                assertEquals("playing", result.activeState?.state)
                assertEquals(0L, result.activeState?.positionMs)
                assertEquals(1, result.activeState?.queueIndex)
                assertEquals(result.activeState, result.recoveryState)
                assertEquals(result.activeState, result.states[device.targetId])
                assertEquals("dlna_initial_seek_failed", result.errorCode)
                assertEquals(AppLanguage.string(R.string.cast_initial_seek_failed), result.error)
                var restored: Pair<CastQueue, Long>? = null
                cast.selectLocal { queue, position -> restored = queue to position }.join()
                assertEquals(CastQueue(listOf(a, b), 1) to 0L, restored)
            } finally {
                releaseSnapshot.release()
                releaseAck.release()
                cast.close()
            }
        }
    }

    @Test fun preAckRestCannotRestoreSameTrackAfterFailedSeek() =
        sameTrackHandoff(HandoffSnapshot.BEFORE_ACK, seekFailed = true)

    @Test fun preAckRestCannotRestoreStoppedTrackAfterSuccessfulHandoff() =
        sameTrackHandoff(HandoffSnapshot.BEFORE_ACK, seekFailed = false)

    @Test fun stalePlayingEventKeepsFailedSeekAndAllowsPostAckRest() =
        sameTrackHandoff(HandoffSnapshot.AFTER_ACK, seekFailed = true)

    @Test fun staleStoppedEventKeepsSuccessfulHandoffAndAllowsPostAckRest() =
        sameTrackHandoff(HandoffSnapshot.AFTER_ACK, seekFailed = false)

    @Test fun timestampOnlyDeviceEventKeepsFailedSeekAndAllowsPostAckRest() =
        sameTrackHandoff(HandoffSnapshot.TIMESTAMP_ONLY, seekFailed = true)

    @Test fun postAckRestUpdatesPlaybackWithoutRestoringRemovedSpeaker() =
        sameTrackHandoff(HandoffSnapshot.SPEAKER_REMOVED, seekFailed = true)

    private enum class HandoffSnapshot { BEFORE_ACK, AFTER_ACK, TIMESTAMP_ONLY, SPEAKER_REMOVED }

    private fun sameTrackHandoff(scenario: HandoffSnapshot, seekFailed: Boolean) = Fixture().use { fixture ->
        runBlocking {
            val refreshBeforeAck = scenario == HandoffSnapshot.BEFORE_ACK
            val b = device.copy(targetId = "node:b", id = "b")
            val track = Track("a", "A", emptyList(), null, 200_000)
            val before = remote.copy(
                targetId = b.targetId, deviceId = b.id, trackId = track.id, queueIndex = 0,
                state = if (seekFailed) "playing" else "stopped", positionMs = if (seekFailed) 63_000 else 0,
                updatedAt = "2026-12-12T01:00:00Z",
            )
            fun snapshot(state: CastPlaybackState) =
                CastSnapshot(listOf(node), listOf(device, b), mapOf(device.targetId to remote, b.targetId to state))
            val fresh = before.copy(state = "paused", positionMs = 12_000)
            val captured = snapshot(if (refreshBeforeAck) before else fresh)
            val live = CastSnapshot(
                listOf(node.copy(name = "Live")), listOf(b.copy(name = "B")), mapOf(b.targetId to before),
            )
            val requested = Channel<Unit>(1)
            val release = Semaphore(0)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> {
                        requested.trySend(Unit)
                        check(release.tryAcquire(5, TimeUnit.SECONDS))
                        json(fixture.gson.toJson(captured))
                    }
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        if (seekFailed && command.deviceId == b.id && command.action == "play_queue") {
                            json("""{"detail":"dlna_initial_seek_failed"}""").setResponseCode(502)
                        } else json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.applyBridgeSnapshot(snapshot(before))
                cast.selectBridgeDevice(device, listOf(track), 0, 97_000).join()
                suspend fun handoff() = cast.selectBridgeDevice(b, listOf(track), 0, 0).join()
                if (!refreshBeforeAck) handoff()
                val refresh = launch { cast.refreshBridge() }
                withTimeout(5_000) { requested.receive() }
                if (refreshBeforeAck) handoff()
                val committed = requireNotNull(cast.state.value.recoveryState)
                assertEquals(b.targetId, committed.targetId)
                assertEquals(if (seekFailed) 0L else 97_000L, committed.positionMs)
                if (seekFailed) assertEquals(committed, cast.state.value.activeState)
                when (scenario) {
                    HandoffSnapshot.BEFORE_ACK -> Unit
                    HandoffSnapshot.AFTER_ACK -> {
                        cast.applyBridgeSnapshot(snapshot(before))
                        assertEquals(committed, cast.state.value.activeState)
                        // A paused report cannot confirm play_queue, but the post-ACK read is authoritative.
                        cast.applyBridgeSnapshot(snapshot(fresh))
                    }
                    HandoffSnapshot.TIMESTAMP_ONLY ->
                        cast.applyBridgeSnapshot(snapshot(before.copy(updatedAt = "2026-12-12T01:00:01Z")))
                    HandoffSnapshot.SPEAKER_REMOVED -> {
                        cast.applyBridgeSnapshot(live)
                        assertEquals(live.devices, cast.state.value.bridgeDevices)
                    }
                }
                if (!refreshBeforeAck) {
                    assertEquals(committed, cast.state.value.activeState)
                    assertEquals(committed, cast.state.value.recoveryState)
                }
                release.release()
                refresh.join()
                val expected = if (refreshBeforeAck) committed else fresh
                assertEquals(expected, cast.state.value.states[b.targetId])
                assertEquals(expected, cast.state.value.activeState)
                assertEquals(expected, cast.state.value.recoveryState)
                if (scenario == HandoffSnapshot.SPEAKER_REMOVED) {
                    assertEquals(live.devices, cast.state.value.bridgeDevices)
                    assertEquals(live.nodes, cast.state.value.nodes)
                    assertEquals("B", cast.state.value.activeTarget?.displayName)
                    assertEquals(mapOf(b.targetId to fresh), cast.state.value.states)
                }
                var restored: Long? = null
                cast.selectLocal { _, position -> restored = position }.join()
                assertEquals(expected.positionMs, restored)
            } finally {
                release.release()
                cast.close()
            }
        }
    }

    @Test fun delayedDeviceEventCannotRestoreThePreviousDuplicateAfterSeekTimeout() =
        duplicateHandoffAfterSeekTimeout(refreshAfterAck = false)

    @Test fun postAckRestPlaybackSupersedesSeekFallbackForFollowingDeviceEvents() =
        duplicateHandoffAfterSeekTimeout(refreshAfterAck = true)

    private fun duplicateHandoffAfterSeekTimeout(refreshAfterAck: Boolean) = Fixture().use { fixture ->
        runBlocking {
            val b = device.copy(targetId = "node:b", id = "b")
            val track = Track("a", "A", emptyList(), null, 200_000)
            val tracks = listOf(track.copy(id = "intro"), track, track)
            val previous = remote.copy(targetId = b.targetId, deviceId = b.id, trackId = track.id,
                queueIndex = 1, positionMs = 3_000, updatedAt = "2026-12-12T01:00:00Z")
            fun snapshot(state: CastPlaybackState) =
                CastSnapshot(listOf(node), listOf(device, b), mapOf(b.targetId to state))
            val rest = AtomicReference(previous)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(snapshot(rest.get())))
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        if (command.deviceId == b.id && command.action == "play_queue") {
                            json("""{"detail":"dlna_initial_seek_timeout"}""").setResponseCode(502)
                        } else json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.refreshBridge()
                cast.selectBridgeDevice(device, tracks, 2, 97_000).join()
                cast.selectBridgeDevice(b, tracks, 0, 0).join()
                val fallback = requireNotNull(cast.state.value.activeState)
                assertEquals("dlna_initial_seek_timeout", fallback.error)
                assertEquals(2, fallback.queueIndex)
                assertEquals(0L, fallback.positionMs)
                val expected = if (refreshAfterAck) {
                    val fresh = previous.copy(state = "playing", positionMs = 2_000, updatedAt = null)
                    rest.set(fresh)
                    cast.refreshBridge()
                    assertEquals(fresh, cast.state.value.activeState)
                    cast.applyBridgeSnapshot(snapshot(fresh))
                    fresh
                } else {
                    cast.applyBridgeSnapshot(snapshot(previous.copy(updatedAt = "2026-12-12T01:00:01Z")))
                    fallback
                }
                val result = cast.state.value
                assertEquals(expected, result.states[b.targetId])
                assertEquals(expected, result.activeState)
                assertEquals(expected, result.recoveryState)
                assertEquals(expected.queueIndex, result.activeQueue?.index)
                var restored: Pair<CastQueue, Long>? = null
                cast.selectLocal { queue, position -> restored = queue to position }.join()
                assertEquals(CastQueue(tracks, requireNotNull(expected.queueIndex)) to expected.positionMs, restored)
            } finally {
                cast.close()
            }
        }
    }

    private fun initialDlnaSeekWarning(warning: String, message: Int, stateBeforeAck: Boolean) = Fixture().use { fixture ->
        runBlocking {
            val track = Track("a", "A", emptyList(), null, 200_000)
            val playRequests = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val releaseAck = Semaphore(0)
            val playback = remote.copy(state = "playing", trackId = track.id, positionMs = 4_000L, error = warning)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(
                        nodes = listOf(node), devices = listOf(device),
                    )))
                    "/api/v1/events" -> MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("event: handoff.updated\ndata: {\"version\":1,\"kind\":\"music\"}\n\nevent: cast.state\ndata: ${fixture.gson.toJson(playback)}\n\n")
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        if (command.action == "play_queue") {
                            playRequests.trySend(command)
                            releaseAck.tryAcquire(5, TimeUnit.SECONDS)
                            json("""{"detail":"$warning"}""").setResponseCode(502)
                        } else json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val updates = Channel<Unit>(Channel.CONFLATED)
            val cast = CastCoordinator(fixture.context, fixture.repository, this, onPlaybackChanged = { updates.trySend(Unit) }) {}
            try {
                suspend fun reportPlayback() {
                    withContext(Dispatchers.Main) { cast.onSessionActive(true) }
                    withTimeout(5_000) { updates.receive(); cast.state.first { it.activeState == playback } }
                }
                val selecting = cast.selectBridgeDevice(device, listOf(track), 0, 97_000L)
                assertEquals(97_000L, withTimeout(5_000) { playRequests.receive() }.positionMs)
                if (stateBeforeAck) reportPlayback()
                // A Play request racing with the pending ACK must not start the same queue again.
                cast.setPlaying(true, listOf(track), 0, 97_000L)
                releaseAck.release()
                selecting.join()
                assertEquals("playing", cast.state.value.activeState?.state)
                assertEquals(if (stateBeforeAck) 4_000L else 0L, cast.state.value.activeState?.positionMs)
                assertEquals(warning, cast.state.value.errorCode)
                assertEquals(AppLanguage.string(message), cast.state.value.error)
                if (!stateBeforeAck) reportPlayback()
                assertEquals(warning, cast.state.value.errorCode)
                assertEquals(AppLanguage.string(message), cast.state.value.error)
                assertEquals(playback, cast.state.value.activeState)
                cast.setPlaying(true, listOf(track), 0, 97_000L)
                assertNull(withTimeoutOrNull(300) { playRequests.receive() })

                var restored: Pair<CastQueue, Long>? = null
                cast.selectLocal { queue, position -> restored = queue to position }.join()
                assertEquals(CastQueue(listOf(track), 0) to 4_000L, restored)
            } finally {
                releaseAck.release()
                cast.close()
            }
        }
    }

    @Test fun resolvesExternalTrackAndUsesItsFavoriteInsteadOfHandsetTrack() = Fixture().use { fixture ->
        runBlocking {
            val handset = Track("handset", "Handset", emptyList(), null, 200_000)
            val external = handset.copy(id = "external", title = "External")
            val playback = remote.copy(state = "playing", trackId = external.id)
            val releaseTrack = Semaphore(0)
            val favorites = Channel<String>(Channel.UNLIMITED)
            fixture.respond { request ->
                when (val path = request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(
                        listOf(node), listOf(device), mapOf(device.targetId to playback),
                    )))
                    "/api/v1/tracks/external" -> {
                        releaseTrack.tryAcquire(5, TimeUnit.SECONDS)
                        json(fixture.gson.toJson(external))
                    }
                    "/api/v1/tracks/external/favorite", "/api/v1/tracks/handset/favorite" -> {
                        favorites.trySend(path)
                        json("{}")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.refreshBridge()
                cast.selectBridgeDevice(device, emptyList(), 0, 0).join()
                assertNull(cast.state.value.displayedTrack(handset))
                releaseTrack.release()
                val resolved = withTimeout(5_000) { cast.state.first { it.remoteTrack != null } }
                assertEquals(external, resolved.displayedTrack(handset))
                assertEquals(external, resolved.displayedTrack(null))
                val favorite = fixture.repository.favorite(checkNotNull(resolved.displayedTrack(handset)))
                cast.updateRemoteTrack(favorite)
                assertEquals("/api/v1/tracks/external/favorite", favorites.tryReceive().getOrNull())
                assertTrue(cast.state.value.displayedTrack(handset)?.loved == true)
                assertFalse(handset.loved)
            } finally {
                releaseTrack.release()
                cast.close()
            }
        }
    }

    @Test fun unresolvedExternalTrackOnlyAllowsLocalReturnWhenSourceIsUnavailable() = Fixture().use { fixture ->
        runBlocking {
            val handset = Track("handset", "Handset", emptyList(), null, 200_000)
            val handsetQueue = CastQueue(listOf(handset), 0, listOf("handset-entry"))
            val external = remote.copy(state = "playing", trackId = "external", positionMs = 15_000L)
            val online = AtomicBoolean(true)
            val trackRequests = AtomicInteger()
            val stopRequests = AtomicInteger()
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(
                        if (online.get()) CastSnapshot(listOf(node), listOf(device), mapOf(device.targetId to external)) else CastSnapshot(),
                    ))
                    "/api/v1/tracks/external" -> {
                        trackRequests.incrementAndGet()
                        MockResponse().setResponseCode(404)
                    }
                    "/api/v1/cast/commands" -> {
                        stopRequests.incrementAndGet()
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.refreshBridge()
                cast.selectBridgeDevice(device, emptyList(), 0, 0).join()
                var queue = handsetQueue
                cast.selectLocalWithQueue({ queue }) { restored, _ -> queue = restored }.join()
                assertTrue(cast.state.value.isCasting)
                assertEquals("command_failed", cast.state.value.errorCode)
                assertEquals(external, cast.state.value.activeState)

                online.set(false)
                cast.refreshBridge(silent = true)
                cast.selectLocalWithQueue({ queue }) { restored, _ -> queue = restored }.join()
                assertFalse(cast.state.value.isCasting)
                assertEquals(handsetQueue, queue)
                assertEquals(3, trackRequests.get())
                assertEquals(0, stopRequests.get())
            } finally {
                cast.close()
            }
        }
    }

    @Test fun localRestoreAndClearWaitForStopAndKeepQueueOnFailure() = Fixture().use { fixture ->
        runBlocking {
            val track = Track("a", "A", listOf("Artist"), null, 200_000)
            val tracks = listOf(track, track.copy(id = "b", title = "B"), track)
            val stopCalls = AtomicInteger()
            val stopStatus = AtomicInteger(502)
            val online = java.util.concurrent.atomic.AtomicBoolean(true)
            val enteredStop = Channel<Unit>(Channel.UNLIMITED)
            val releaseStop = java.util.concurrent.Semaphore(0)
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(
                        if (online.get()) CastSnapshot(
                            listOf(node), listOf(device), mapOf(device.targetId to remote.copy(
                                trackId = track.id, state = "playing", positionMs = 97_000L,
                            )),
                        ) else CastSnapshot()
                    ))
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        if (command.action == "stop") {
                            stopCalls.incrementAndGet()
                            enteredStop.trySend(Unit)
                            if (stopStatus.get() == 200) releaseStop.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS)
                            if (stopStatus.get() != 200) return@respond json("""{"detail":"stop_failed"}""").setResponseCode(502)
                        } else assertEquals(2, command.startIndex)
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            try {
                cast.selectBridgeDevice(device, tracks, 2, 0).join()
                cast.refreshBridge()
                var restored: Pair<CastQueue, Long>? = null
                var clears = 0
                cast.selectLocal { queue, position -> restored = queue to position }.join()
                assertEquals(Unit, enteredStop.tryReceive().getOrThrow())
                assertNull(restored)
                assertEquals(device.targetId, cast.state.value.activeTarget?.targetKey)
                assertEquals("command_failed", cast.state.value.errorCode)
                assertEquals(2, cast.state.value.activeQueue?.index)

                cast.clearQueue { clears++ }.join()
                assertEquals(Unit, enteredStop.tryReceive().getOrThrow())
                assertEquals(0, clears)
                assertEquals("playing", cast.state.value.activeState?.state)

                stopStatus.set(200)
                val clearing = cast.clearQueue { clears++ }
                withTimeout(5_000) { enteredStop.receive() }
                assertEquals(0, clears)
                assertEquals(2, cast.state.value.activeQueue?.index)
                releaseStop.release()
                clearing.join()
                assertEquals(1, clears)
                assertNull(cast.state.value.activeQueue)
                assertEquals("stopped", cast.state.value.activeState?.state)

                cast.selectLocal().also {
                    withTimeout(5_000) { enteredStop.receive() }
                    releaseStop.release()
                }.join()
                cast.selectBridgeDevice(device, tracks, 2, 0).join()
                cast.refreshBridge()
                val switching = cast.selectLocal { queue, position -> restored = queue to position }
                withTimeout(5_000) { enteredStop.receive() }
                assertTrue(cast.state.value.isCasting)
                assertNull(restored)
                releaseStop.release()
                switching.join()
                assertFalse(cast.state.value.isCasting)
                assertEquals(CastQueue(tracks, 2) to 97_000L, restored)

                cast.selectBridgeDevice(device, tracks, 2, 0).join()
                cast.refreshBridge()
                online.set(false)
                cast.refreshBridge()
                restored = null
                val stopsBeforeOffline = stopCalls.get()
                cast.selectLocal { queue, position -> restored = queue to position }.join()
                assertFalse(cast.state.value.isCasting)
                assertEquals(stopsBeforeOffline, stopCalls.get())
                assertEquals(CastQueue(tracks, 2) to 97_000L, restored)
            } finally {
                releaseStop.release()
                cast.close()
            }
        }
    }

    @Test fun delayedClearKeepsNewHandsetQueueAndRecognizesNewRendererSessions() = Fixture().use { fixture ->
        runBlocking {
            val a = Track("a", "A", emptyList(), null, 200_000)
            val c = a.copy(id = "c", title = "C")
            val playingA = remote.copy(state = "playing", trackId = a.id, queueIndex = 0, positionMs = 15_000L,
                updatedAt = "2026-12-12T01:00:00Z")
            val reported = AtomicReference(playingA)
            val enteredStop = Channel<Unit>(Channel.UNLIMITED)
            val releaseStop = Semaphore(0)
            val holdSnapshot = AtomicBoolean(false)
            val enteredSnapshot = Channel<Unit>(Channel.UNLIMITED)
            val releaseSnapshot = Semaphore(0)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> {
                        val playback = reported.get()
                        if (holdSnapshot.getAndSet(false)) {
                            enteredSnapshot.trySend(Unit)
                            releaseSnapshot.tryAcquire(5, TimeUnit.SECONDS)
                        }
                        json(fixture.gson.toJson(CastSnapshot(listOf(node), listOf(device), mapOf(device.targetId to playback))))
                    }
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        if (command.action == "stop") {
                            enteredStop.trySend(Unit)
                            releaseStop.tryAcquire(5, TimeUnit.SECONDS)
                        }
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.refreshBridge()
                cast.selectBridgeDevice(device, listOf(a), 0, 0).join()
                var handsetQueue = listOf(a)
                suspend fun beginClear() = cast.clearQueue { handsetQueue = emptyList() }.also {
                    withTimeout(5_000) { enteredStop.receive() }
                }
                suspend fun finishClear(clearing: kotlinx.coroutines.Job) {
                    releaseStop.release()
                    clearing.join()
                }

                val staleClear = beginClear()
                handsetQueue = listOf(c)
                cast.onQueueEdited()
                finishClear(staleClear)
                assertEquals(listOf(c), handsetQueue)
                assertFalse(cast.state.value.queueCleared)
                assertFalse(cast.state.value.busy)

                holdSnapshot.set(true)
                val preClear = launch { cast.refreshBridge(silent = true) }
                withTimeout(5_000) { enteredSnapshot.receive() }
                finishClear(beginClear())
                releaseSnapshot.release()
                preClear.join()
                assertEquals("stopped", cast.state.value.states[device.targetId]?.state)
                assertTrue(handsetQueue.isEmpty())
                assertTrue(cast.state.value.queueCleared)
                cast.refreshBridge(silent = true)
                assertTrue(cast.state.value.queueCleared)
                assertNull(cast.state.value.activeState?.trackId)

                val restartedA = playingA.copy(updatedAt = "2026-12-12T09:00:01+08:00")
                reported.set(restartedA)
                cast.refreshBridge(silent = true)
                assertFalse(cast.state.value.queueCleared)
                assertEquals(restartedA, cast.state.value.activeState)

                finishClear(beginClear())
                val bufferingB = playingA.copy(state = "buffering", trackId = "b", positionMs = 0L)
                reported.set(bufferingB)
                cast.refreshBridge(silent = true)
                assertFalse(cast.state.value.queueCleared)
                assertEquals(bufferingB, cast.state.value.activeState)

                val stoppedBeforeAck = beginClear()
                reported.set(bufferingB.copy(state = "stopped", trackId = null, queueIndex = null))
                cast.refreshBridge(silent = true)
                finishClear(stoppedBeforeAck)
                assertTrue(cast.state.value.queueCleared)
                val restartedB = bufferingB.copy(state = "playing", positionMs = 1_000L)
                reported.set(restartedB)
                cast.refreshBridge(silent = true)
                assertFalse(cast.state.value.queueCleared)
                assertEquals(restartedB, cast.state.value.activeState)
            } finally {
                releaseStop.release()
                releaseSnapshot.release()
                cast.close()
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun stoppedReportAfterClearKeepsMediaSessionStepCommandsDisabledUntilPlaybackRestarts() = Fixture().use { fixture ->
        runBlocking {
            val track = Track("a", "A", emptyList(), null, 200_000)
            val playing = remote.copy(state = "playing", trackId = track.id, queueIndex = 0, positionMs = 15_000L)
            val snapshotPlayback = AtomicReference<CastPlaybackState?>(playing)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(
                        listOf(node), listOf(device), listOfNotNull(snapshotPlayback.get()).associateBy { it.targetId },
                    )))
                    "/api/v1/cast/commands" -> json("""{"ok":true}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            withContext(Dispatchers.Main) {
                val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
                val local = ExoPlayer.Builder(fixture.context).build()
                val player = CastSessionPlayer(local, CastSessionBinding(), { true }) { track }
                try {
                    cast.refreshBridge()
                    cast.selectBridgeDevice(device, emptyList(), 0, 0).join()
                    cast.clearQueue(local::clearMediaItems).join()
                    suspend fun report(playback: CastPlaybackState?) {
                        snapshotPlayback.set(playback)
                        cast.refreshBridge(silent = true)
                        player.updateCastState(cast.state.value)
                    }
                    val stepCommands = listOf(
                        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    )
                    for (stale in listOf(
                        null, playing.copy(volume = 80),
                        playing.copy(state = "paused", trackId = "other"),
                        playing.copy(state = "error"),
                    )) {
                        report(stale)
                        assertTrue(cast.state.value.queueCleared)
                        assertEquals("stopped", cast.state.value.activeState?.state)
                    }
                    val restarted = playing.copy(state = "buffering", positionMs = 0L)
                    report(restarted)
                    assertFalse(cast.state.value.queueCleared)
                    assertEquals(restarted, cast.state.value.activeState)

                    cast.clearQueue(local::clearMediaItems).join()
                    val stopped = playing.copy(state = "stopped", trackId = null, queueIndex = null, positionMs = 0L)
                    report(stopped)
                    assertTrue(cast.state.value.queueCleared)
                    assertNull(cast.state.value.clearedPlayback)
                    assertEquals(stopped, cast.state.value.activeState)
                    assertTrue(stepCommands.none { player.getState().availableCommands.contains(it) })

                    report(playing.copy(positionMs = 0L))
                    assertFalse(cast.state.value.queueCleared)
                    assertEquals(Player.STATE_READY, player.getState().playbackState)
                    assertTrue(stepCommands.all { player.getState().availableCommands.contains(it) })
                } finally {
                    cast.close()
                    local.release()
                }
            }
        }
    }

    @Test fun inAppPlayFromStoppedSupersedesPendingClear() = inAppPlaySupersedesPendingClear(retryHandoff = false)

    @Test fun inAppPlayRetryingHandoffSupersedesPendingClear() = inAppPlaySupersedesPendingClear(retryHandoff = true)

    private fun inAppPlaySupersedesPendingClear(retryHandoff: Boolean) = Fixture().use { fixture ->
        runBlocking {
            val track = Track("a", "A", emptyList(), null, 200_000)
            val stopped = remote.copy(state = "stopped")
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val releaseStop = Semaphore(0)
            val failFirstPlay = AtomicBoolean(retryHandoff)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(
                        listOf(node), listOf(device), mapOf(device.targetId to stopped),
                    )))
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(command)
                        if (command.action == "stop") releaseStop.tryAcquire(5, TimeUnit.SECONDS)
                        if (command.action == "play_queue" && failFirstPlay.getAndSet(false)) {
                            json("""{"detail":"cast_command_failed"}""").setResponseCode(502)
                        } else json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
            try {
                cast.refreshBridge()
                val tracks = listOf(track)
                cast.selectBridgeDevice(device, if (retryHandoff) tracks else emptyList(), 0, 0).join()
                suspend fun command() = withTimeout(5_000) { commands.receive() }
                if (retryHandoff) assertEquals("play_queue", command().action)
                var handsetQueue = tracks
                val clearing = cast.clearQueue { handsetQueue = emptyList() }
                assertEquals("stop", command().action)
                val beforePlay = cast.queueRevision
                cast.toggle(handsetQueue, 0, 0)
                assertEquals(beforePlay + 1, cast.queueRevision)
                releaseStop.release()
                clearing.join()
                val play = command()
                assertEquals("play_queue", play.action)
                assertEquals(listOf(track.id), play.trackIds)
                assertEquals(tracks, handsetQueue)
                assertFalse(cast.state.value.queueCleared)
            } finally {
                releaseStop.release()
                cast.close()
            }
        }
    }

    @Test fun mediaSessionPausedPlaySupersedesClearAndReplaysAfterResumeFails() =
        mediaSessionPausedPlayAndClear(clearLast = false)

    @Test fun mediaSessionPausedPlayRestoresRemoteDuplicateWhenStopArrivesBeforeClearAck() =
        mediaSessionPausedPlayAndClear(clearLast = false, reportStopped = true)

    @Test fun mediaSessionClearSupersedesQueuedPausedPlay() =
        mediaSessionPausedPlayAndClear(clearLast = true)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun mediaSessionPausedPlayAndClear(clearLast: Boolean, reportStopped: Boolean = false) = Fixture().use { fixture ->
        runBlocking {
            val track = Track("a", "A", emptyList(), null, 200_000)
            val tracks = if (reportStopped) listOf(track, track) else listOf(track)
            val paused = remote.copy(state = "paused", trackId = track.id, queueIndex = tracks.lastIndex, positionMs = 97_000L)
            val playback = AtomicReference(paused)
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val releaseStop = Semaphore(0)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(
                        listOf(node), listOf(device), mapOf(device.targetId to playback.get()),
                    )))
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(command)
                        when (command.action) {
                            "stop" -> {
                                releaseStop.tryAcquire(5, TimeUnit.SECONDS)
                                playback.set(remote.copy(state = "stopped"))
                            }
                            "resume" -> return@respond json("""{"detail":"cast_command_failed"}""").setResponseCode(502)
                            "play_queue" -> playback.set(paused.copy(state = "playing"))
                        }
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            withContext(Dispatchers.Main) {
                val local = ExoPlayer.Builder(fixture.context).build()
                val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
                val binding = CastSessionBinding().also { it.coordinator.value = cast }
                val player = CastSessionPlayer(local, binding, { true }) { id -> track.takeIf { it.id == id } }
                try {
                    local.setMediaItem(MediaItem.Builder().setMediaId("a-entry").setUri("https://example.test/a")
                        .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                            putString("track_id", track.id)
                        }).build()).build())
                    suspend fun command() = withTimeout(5_000) { commands.receive() }
                    if (reportStopped) {
                        cast.selectBridgeDevice(device, tracks, tracks.lastIndex, 0L).join()
                        assertEquals("play_queue", command().action)
                        playback.set(paused)
                    } else {
                        cast.selectBridgeDevice(device, emptyList(), 0, 0L).join()
                    }
                    cast.refreshBridge()
                    player.updateCastState(cast.state.value)

                    val pendingClear = cast.clearQueue(local::clearMediaItems)
                    assertEquals("stop", command().action)
                    assertEquals(0L, local.currentPosition)
                    val beforePlay = cast.queueRevision
                    player.play()
                    assertEquals(beforePlay + 1, cast.queueRevision)
                    if (reportStopped) {
                        playback.set(remote.copy(state = "stopped"))
                        cast.refreshBridge()
                        assertEquals("stopped", cast.state.value.activeState?.state)
                    }
                    val lastClear = if (clearLast) cast.clearQueue(local::clearMediaItems) else null
                    releaseStop.release(if (clearLast) 2 else 1)
                    pendingClear.join()
                    if (lastClear != null) {
                        lastClear.join()
                        assertEquals("stop", command().action)
                        assertNull(commands.tryReceive().getOrNull())
                        assertEquals(0, local.mediaItemCount)
                        assertTrue(cast.state.value.queueCleared)
                    } else {
                        if (!reportStopped) assertEquals("resume", command().action)
                        val replay = command()
                        assertEquals("play_queue", replay.action)
                        assertEquals(tracks.map { it.id }, replay.trackIds)
                        assertEquals(tracks.lastIndex, replay.startIndex)
                        assertEquals(97_000L, replay.positionMs)
                        withTimeout(5_000) { cast.state.first { !it.busy && it.activeQueue != null } }
                        cast.refreshBridge()
                        assertEquals("playing", cast.state.value.activeState?.state)
                        assertEquals(1, local.mediaItemCount)
                        assertFalse(cast.state.value.queueCleared)
                    }
                } finally {
                    releaseStop.release(2)
                    cast.close()
                    local.release()
                }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun mediaSessionSelectionAndClearHonorTheirOrder() = Fixture().use { fixture ->
        runBlocking {
            val a = Track("a", "A", emptyList(), null, 200_000)
            val tracks = listOf(a, a.copy(id = "b", title = "B"))
            val playback = AtomicReference(remote.copy(state = "playing", trackId = a.id, queueIndex = 0))
            val commands = Channel<CastCommandRequest>(Channel.UNLIMITED)
            val releaseStop = Semaphore(0)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/cast/devices" -> json(fixture.gson.toJson(CastSnapshot(
                        listOf(node), listOf(device), mapOf(device.targetId to playback.get()),
                    )))
                    "/api/v1/cast/commands" -> {
                        val command = fixture.gson.fromJson(request.body.readUtf8(), CastCommandRequest::class.java)
                        commands.trySend(command)
                        if (command.action == "stop") {
                            releaseStop.tryAcquire(5, TimeUnit.SECONDS)
                            playback.set(remote)
                        } else if (command.action == "play_queue") {
                            playback.set(remote.copy(state = "playing", trackId = command.trackIds?.get(command.startIndex ?: 0)))
                        }
                        json("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            withContext(Dispatchers.Main) {
                val local = ExoPlayer.Builder(fixture.context).build()
                val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
                val binding = CastSessionBinding().also { it.coordinator.value = cast }
                val player = CastSessionPlayer(local, binding, { true }) { id -> tracks.firstOrNull { it.id == id } }
                try {
                    local.setMediaItems(tracks.map { track ->
                        MediaItem.Builder().setMediaId("${track.id}-entry").setUri("https://example.test/${track.id}")
                            .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                                putString("track_id", track.id)
                            }).build()).build()
                    })
                    cast.refreshBridge()
                    cast.selectBridgeDevice(device, emptyList(), 0, 0).join()
                    player.updateCastState(cast.state.value)
                    suspend fun command() = withTimeout(5_000) { commands.receive() }
                    val firstClear = cast.clearQueue(local::clearMediaItems)
                    assertEquals("stop", command().action)
                    player.handleSeek(1, 0L, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
                    releaseStop.release()
                    firstClear.join()
                    assertEquals(2, local.mediaItemCount)
                    val selected = command()
                    assertEquals("play_queue", selected.action)
                    assertEquals("b", selected.trackIds?.get(selected.startIndex ?: 0))
                    withTimeout(5_000) { cast.state.first { it.activeQueue?.index == 1 } }
                    cast.refreshBridge()
                    assertEquals("b", cast.state.value.activeState?.trackId)
                    player.updateCastState(cast.state.value)

                    val pendingClear = cast.clearQueue(local::clearMediaItems)
                    assertEquals("stop", command().action)
                    player.handleSeek(1, 0L, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
                    val lastClear = cast.clearQueue(local::clearMediaItems)
                    releaseStop.release(2)
                    pendingClear.join()
                    lastClear.join()
                    assertEquals("stop", command().action)
                    assertNull(commands.tryReceive().getOrNull())
                    assertEquals(0, local.mediaItemCount)
                    assertEquals("stopped", cast.state.value.activeState?.state)
                } finally {
                    releaseStop.release(2)
                    cast.close()
                    local.release()
                }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun mediaSessionProjectsRemoteLoadingWhileLocalPlayerBuffers() = runBlocking(Dispatchers.Main) {
        val engine = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            engine.setMediaItem(MediaItem.fromUri("https://example.test/local"))
            val local = object : Player by engine {
                override fun getPlaybackState() = Player.STATE_BUFFERING
                override fun isLoading() = true
            }
            val player = CastSessionPlayer(local, CastSessionBinding(), { true }) { null }
            val cast = CastUiState(activeTarget = ActiveCastTarget.Bridge(device))
            player.updateCastState(cast)
            assertEquals(Player.STATE_BUFFERING, player.playbackState)
            assertTrue(player.isLoading)

            for ((status, expected) in listOf(
                "stopped" to Player.STATE_IDLE,
                "error" to Player.STATE_IDLE,
                "playing" to Player.STATE_READY,
                "paused" to Player.STATE_READY,
                "buffering" to Player.STATE_BUFFERING,
                "unknown" to Player.STATE_IDLE,
            )) {
                player.updateCastState(cast.copy(activeState = remote.copy(state = status)))
                assertEquals(status, expected, player.playbackState)
                assertEquals(status, status == "buffering", player.isLoading)
                assertEquals(status, status == "error", player.playerError != null)
                assertEquals(status, 0, player.currentMediaItemIndex)
                assertEquals(status, 1, player.mediaItemCount)
            }
        } finally {
            engine.release()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun mediaSessionReportsDuplicateOccurrenceAndIdleStatesWithStopAvailable() = Fixture().use { fixture ->
        runBlocking {
            val first = Track("a", "A", listOf("Artist"), null, 200_000)
            val tracks = listOf(first, first.copy(id = "b"), first)
            withContext(Dispatchers.Main) {
                val local = ExoPlayer.Builder(fixture.context).build()
                try {
                    local.setMediaItems(tracks.map { track ->
                        MediaItem.Builder().setMediaId(track.id).setUri("https://example.test/${track.id}")
                            .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                                putString("track_id", track.id)
                            }).build()).build()
                    })
                    val player = CastSessionPlayer(local, CastSessionBinding(), { true }) { null }
                    val cast = CastUiState(
                        activeTarget = ActiveCastTarget.Bridge(device),
                        activeQueue = CastQueue(tracks, 2),
                        activeState = remote.copy(trackId = first.id, state = "playing"),
                    )
                    player.updateCastState(cast)
                    assertEquals(2, player.currentMediaItemIndex)
                    assertEquals(Player.STATE_READY, player.playbackState)
                    val external = remote.copy(state = "playing", trackId = "external", positionMs = 9_500L)
                    val priorQueue = CastQueue(tracks.take(2), 0)
                    val externalQueue = priorQueue.reported(external)
                    assertEquals(-1, externalQueue.index)
                    player.updateCastState(cast.copy(activeQueue = externalQueue, activeState = external))
                    val projected = player.getState()
                    assertEquals(Player.STATE_READY, projected.playbackState)
                    assertTrue(projected.playWhenReady)
                    assertEquals(9_500L, player.currentPosition)
                    assertEquals("external", player.currentMediaItem?.mediaId)
                    assertEquals(3, local.mediaItemCount)
                    local.clearMediaItems()
                    val track = first.copy(id = "external", title = "External song", album = "External album")
                    player.updateCastState(cast.copy(activeQueue = null, activeState = external, remoteTrack = track))
                    assertEquals(1, player.mediaItemCount)
                    assertEquals(0, local.mediaItemCount)
                    assertEquals(Player.STATE_READY, player.playbackState)
                    assertTrue(player.playWhenReady)
                    assertEquals("External song", player.mediaMetadata.title)
                    assertEquals(9_500L, player.currentPosition)
                    player.updateCastState(cast.copy(activeState = external.copy(state = "buffering")))
                    assertEquals(Player.STATE_BUFFERING, player.playbackState)
                    assertTrue(player.isLoading)
                    player.updateCastState(cast.copy(activeState = cast.activeState?.copy(state = "stopped")))
                    assertEquals(Player.STATE_IDLE, player.playbackState)
                    assertFalse(player.isPlaying)
                    assertNull(player.playerError)
                    player.updateCastState(cast.copy(activeState = cast.activeState?.copy(state = "error", error = "remote failure")))
                    assertEquals(Player.STATE_IDLE, player.playbackState)
                    assertEquals("remote failure", player.playerError?.message)
                    local.clearMediaItems()
                    assertTrue(player.availableCommands.contains(Player.COMMAND_STOP))
                } finally {
                    local.release()
                }
            }
        }
    }

    @Test fun collapsedPlayingBookKeepsItsMiniPlayerOverProjectedCastPlayback() {
        val music = Track("a", "Remote music", listOf("Artist"), null, 200_000)
        val state = MusicState(title = "Library", current = music, bookBarActive = true, playing = true)
        assertTrue(showBookMiniPlayer(state, bookPlaying = true))
        assertTrue(showBookMiniPlayer(state.copy(playing = false, buffering = true), bookPlaying = true))
        assertFalse(showBookMiniPlayer(state, bookPlaying = false))
        assertFalse(showBookMiniPlayer(state.copy(bookBarActive = false), bookPlaying = true))
    }

    @Test fun contributorWorksKeepSourceLibraryThroughPaginationIndexAndPlayback() = Fixture().use { fixture ->
        runBlocking {
            val source = "track-library"
            val selected = "browsing-library"
            val track = Track("song", "Song", listOf("Béla strasse"), null, 20_000L, libraryId = source)
            val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
            val groups = (listOf("0–9") + ('A'..'Z').map(Char::toString) + "#").joinToString(",") {
                """{"key":"$it","count":0,"offset":null}"""
            }
            fixture.respond { request ->
                val url = checkNotNull(request.requestUrl)
                val offset = url.queryParameter("offset")?.toInt() ?: 0
                val limit = url.queryParameter("limit")?.toInt() ?: 50
                if (request.getHeader("X-Wildstring-Library") != source)
                    return@respond json("""{"detail":"artist_not_found"}""").setResponseCode(404)
                paths.add("${url.encodedPath}:$offset:$limit")
                when (url.encodedPath) {
                    "/api/v1/artists" -> json(fixture.gson.toJson(Page(listOf(Artist("artist", "Béla strasse", 1, null)), 1, limit, offset)))
                    "/api/v1/artists/artist/tracks" -> json(fixture.gson.toJson(Page(
                        (offset until minOf(offset + limit, 51)).map { track.copy(id = "song-$it") }, 51, limit, offset,
                    )))
                    "/api/v1/artists/artist/albums" -> json(fixture.gson.toJson(Page<Album>(emptyList(), 0, limit, offset)))
                    "/api/v1/browse-index" -> json("""{"kind":"tracks","total":51,"groups":[$groups]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val repository = fixture.repository
            repository.selectLibrary(selected)
            val credit = repository.findArtist("Béla\u0085strasse", "lyricist", track.libraryId, true)!!
            val works = CatalogQuery(title = credit.name, kind = "tracks", collection = "artists",
                collectionId = credit.id, role = "lyricist", libraryId = selected, artistLibraryId = track.libraryId)
            assertEquals(50, repository.catalog(works).tracks.size)
            assertEquals(listOf("song-50"), repository.catalog(works.copy(offset = 50)).tracks.map { it.id })
            assertTrue(repository.catalog(works.copy(kind = "albums")).albums.isEmpty())
            assertEquals(51, repository.browseIndex(works)?.total)
            assertEquals(listOf("song-50"), repository.playbackPage(works, 50, 1).items.map { it.id })
            assertTrue(paths.contains("/api/v1/artists/artist/tracks:50:1"))
            assertEquals(selected, repository.selectedLibraryId)
        }
    }

    @Test fun artistNameLookupUsesExactNormalizedCreditAndTrackLibrary() = Fixture().use { fixture ->
        runBlocking {
            val calls = AtomicInteger()
            val longCredit = "🎵".repeat(257)
            fixture.respond { request ->
                calls.incrementAndGet()
                val library = request.getHeader("X-Wildstring-Library")
                val id = if (library == "track-library") "correct-person" else "other-person"
                val path = request.requestUrl!!
                assertEquals("/api/v1/artists", path.encodedPath)
                assertEquals("lyricist", path.queryParameter("role"))
                val offset = path.queryParameter("offset")!!.toInt()
                val items = when (path.queryParameter("q")) {
                    "Partial" -> listOf(Artist("partial", "Partial Match", 1, null))
                    longCredit -> if (path.queryParameter("exact") == "true") listOf(Artist("long", longCredit, 1, null)) else emptyList()
                    "STRASSE Name" -> if (path.queryParameter("exact") == "true") {
                        listOf(Artist(id, "Ｓtraße　Name", 1, null))
                    } else if (offset == 20) {
                        listOf(Artist(id, "Ｓtraße　Name", 1, null))
                    } else List(20) { Artist("partial-$it", "STRASSE Name $it", 1, null) }
                    else -> emptyList()
                }
                val total = if (path.queryParameter("q") == "STRASSE Name" && path.queryParameter("exact") == null) 21 else items.size
                json(fixture.gson.toJson(Page(items, total, 20, offset)))
            }
            val repository = fixture.repository
            repository.selectLibrary("another-library")
            assertEquals("correct-person", repository.findArtist("STRASSE Name", "lyricist", "track-library", true)?.id)
            assertEquals("other-person", repository.findArtist("STRASSE Name", "lyricist", null, true)?.id)
            assertEquals("long", repository.findArtist(longCredit, "lyricist", "track-library", true)?.id)
            assertNull(repository.findArtist("Partial", "lyricist", "track-library", false))
            assertNull(repository.findArtist(longCredit, "lyricist", "track-library", false))
            assertEquals("correct-person", repository.findArtist("STRASSE Name", "lyricist", "track-library", false)?.id)
            assertEquals(6, calls.get())
        }
    }

    @Test fun draftRevertsReloadSameTrackLyricsAndEvictOnlyAffectedArtwork() = Fixture().use { fixture ->
        runBlocking {
            val repository = fixture.repository
            val owner = repository.session.cacheScope()
            val cache = repository.cache
            val images = ApplicationModule.images(fixture.context, repository.client)
            val cover = repository.cover("song")
            val unrelatedCover = repository.cover("another")
            val artwork = byteArrayOf(1, 2, 3)
            cache.put(cover, artwork, owner, cover = true)
            cache.put(unrelatedCover, artwork, owner, cover = true)
            val memory = checkNotNull(images.memoryCache)
            val coverKey = MemoryCache.Key("$owner:$cover:0")
            val backdropKey = MemoryCache.Key("$owner:atmosphere:$cover:0")
            val unrelatedKey = MemoryCache.Key("$owner:$unrelatedCover:0")
            val value = MemoryCache.Value(android.graphics.Bitmap.createBitmap(10, 10, android.graphics.Bitmap.Config.ARGB_8888))
            for (key in listOf(coverKey, backdropKey, unrelatedKey)) memory[key] = value
            val lyricVersion = AtomicInteger()
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/agent/drafts/lyrics/revert" -> {
                        lyricVersion.incrementAndGet()
                        json("""{"kind":"lyrics_batch","status":"reverted","result":{"track_ids":["song","other"]}}""")
                    }
                    "/api/v1/agent/drafts/cover/revert" -> json("""{"kind":"cover","status":"reverted","result":{"track_id":"song","track_ids":["song"]}}""")
                    "/api/v1/tracks/song/lyrics", "/api/v1/tracks/other/lyrics", "/api/v1/tracks/another/lyrics" -> {
                        val line = if (lyricVersion.get() == 0) "Draft line" else "Restored line"
                        json("""{"kind":"plain","lines":[{"text":"$line"}]}""")
                    }
                    "/api/v1/agent/notifications" -> json("""{"items":[],"total":0}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val reloads = Channel<Lyrics>(Channel.UNLIMITED)
            var current = "song"
            val agent = AgentPlatform(repository) { scope, draft ->
                refreshRevertedTrackAssets(repository, images, scope, draft, { current }) {
                    val id = current
                    launch { reloads.send(repository.lyrics(id)) }
                }
            }
            try {
                assertEquals("Draft line", repository.lyrics(current).lines.single().text)
                assertEquals("Draft line", repository.lyrics("other").lines.single().text)
                assertEquals("Draft line", repository.lyrics("another").lines.single().text)
                agent.revertDraft("lyrics", 1)
                val lyrics = withTimeout(5_000) { reloads.receive() }
                assertEquals("Restored line", lyrics.lines.single().text)
                assertEquals(lyrics, repository.cachedLyrics(current))
                assertNull(repository.cachedLyrics("other"))
                assertEquals("Draft line", repository.cachedLyrics("another")?.lines?.single()?.text)
                assertNotNull(cache.read(cover, cover = true))
                current = "another"
                agent.revertDraft("cover", 1)
                assertTrue(reloads.tryReceive().isFailure)
                assertNull(cache.read(cover, cover = true))
                assertNull(memory[coverKey])
                assertNull(memory[backdropKey])
                assertEquals(1L, cache.coverRevisions.value[cover])
                assertNotNull(cache.read(unrelatedCover, cover = true))
                assertNotNull(memory[unrelatedKey])
            } finally {
                images.shutdown()
            }
        }
    }

    @Test fun successfulDraftRevertNotifiesCatalogBeforeRefreshingInbox() = Fixture().use { fixture ->
        runBlocking {
            val notifications = AtomicInteger()
            val playlist = Playlist("deleted", "Draft list", "manual", 1, 0, null)
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/agent/drafts/new-list/revert" -> json("""{
                        "id":"new-list","kind":"playlist","status":"reverted",
                        "payload":{"name":"Draft list","track_ids":["song"]},"result":{"playlist_id":"deleted"}
                    }""")
                    "/api/v1/agent/drafts/conflict/revert" -> json("""{"detail":{"code":"draft_revert_conflict"}}""").setResponseCode(409)
                    "/api/v1/playlists" -> json(fixture.gson.toJson(if (notifications.get() == 0) {
                        Page(listOf(playlist), 1, 50, 0)
                    } else Page<Playlist>(emptyList(), 0, 50, 0)))
                    "/api/v1/agent/notifications" -> {
                        notifications.incrementAndGet()
                        json("""{"items":[],"total":0}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val catalog = CatalogQuery(kind = "playlists")
            assertEquals(playlist.id, fixture.repository.catalog(catalog).playlists.single().id)
            assertNotNull(fixture.repository.cachedCatalog(catalog))
            val revision = fixture.repository.cache.catalogRevision
            val agent = AgentPlatform(fixture.repository) { owner, draft ->
                assertEquals(0, notifications.get())
                assertEquals(fixture.repository.session.cacheScope(), owner)
                assertEquals("deleted", revertedCreatedPlaylistId(draft))
                fixture.repository.cache.invalidateCatalog(owner)
            }
            assertTrue(runCatching { agent.revertDraft("conflict", 1) }.exceptionOrNull() is AgentApiException)
            assertEquals(revision, fixture.repository.cache.catalogRevision)
            assertEquals("reverted", agent.revertDraft("new-list", 2).text("status"))
            assertEquals(revision + 1, fixture.repository.cache.catalogRevision)
            assertEquals(1, notifications.get())
            assertNull(fixture.repository.cachedCatalog(catalog))
            assertTrue(fixture.repository.catalog(catalog).playlists.isEmpty())
        }
    }

    private class Fixture : AutoCloseable {
        val context = RuntimeEnvironment.getApplication()
        val gson = networkGson()
        private val session = SessionStore(context)
        private val settings = AppSettings(context)
        private val cache = ClientCache(context, session, settings)
        private val client = ApplicationModule.client(session, cache)
        private val database = Room.inMemoryDatabaseBuilder(context, QueueDatabase::class.java).build()
        val repository = Repository(context, session, client, database, cache, settings, OfflineDownloads(context, session, client))
        val server = MockWebServer()

        init {
            AppLanguage.install(context)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            session.configure(server.url("/").toString(), true)
            session.write("wildstring_session=synthetic; Path=/; Max-Age=3600")
            session.bindAccount(Account("audit", "audit", "owner"))
        }

        fun respond(response: (RecordedRequest) -> MockResponse) {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = response(request)
            }
        }

        override fun close() {
            session.invalidate()
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            database.close()
            server.close()
        }
    }

    private companion object {
        val lanSpeaker = DlnaDevice("uuid:speaker", "dlna:speaker", "Speaker", "", "", "", "http://127.0.0.1/description",
            "127.0.0.1", 80, "http://127.0.0.1/control", null, null)
        val node = CastNode(id = "node", name = "Node", online = true)
        val device = CastDevice(targetId = "node:speaker", nodeId = "node", id = "speaker", name = "Speaker",
            capabilities = CastCapabilities(canSeek = true, canPause = true))
        val remote = CastPlaybackState(nodeId = "node", targetId = device.targetId, deviceId = device.id, state = "paused")
        fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    }
}
