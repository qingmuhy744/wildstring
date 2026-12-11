package com.wildstring.app

import android.app.Application
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.cast.CastCoordinator
import com.wildstring.app.data.*
import com.wildstring.app.playback.CastSessionBinding
import com.wildstring.app.playback.CastSessionPlayer
import com.wildstring.app.ui.refreshRevertedTrackAssets
import coil.memory.MemoryCache
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
            val cast = CastCoordinator(fixture.context, fixture.repository, this) {}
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
                cast.selectBridgeDevice(device, tracks, tracks.first().id, 0)
                suspend fun assertCommand(action: String, position: Long? = null): CastCommandRequest {
                    val command = withTimeout(5_000) { commands.receive() }
                    assertEquals(device.id, command.deviceId)
                    assertEquals(action, command.action)
                    if (position != null) assertEquals(position, command.positionMs)
                    return command
                }
                assertCommand("play_queue")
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
                assertTrue(commands.tryReceive().isFailure)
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
                cast.selectBridgeDevice(device, listOf(first, second, first), first.id, 0)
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
                cast.selectBridgeDevice(device, listOf(local), local.id, 1_000L)
                assertEquals("play_queue", nextCommand().action)
                cast.refreshBridge()
                cast.selectBridgeDevice(alternate, listOf(local), local.id, 1_000L)
                assertEquals("stop", nextCommand().action)
                val failure = withTimeout(5_000) { cast.state.first { !it.busy && it.errorCode == "command_failed" } }
                assertEquals(device.targetId, failure.activeTarget?.targetKey)
                assertTrue(commands.tryReceive().isFailure)

                stopResponse.set(409)
                cast.selectBridgeDevice(alternate, listOf(local), local.id, 1_000L)
                assertEquals(device.id, nextCommand().deviceId)
                val recovered = nextCommand()
                assertEquals("play_queue", recovered.action)
                assertEquals(alternate.id, recovered.deviceId)
                assertEquals(listOf(remoteTrack.id), recovered.trackIds)
                assertEquals(13_000L, recovered.positionMs)

                cast.selectBridgeDevice(device, listOf(local), local.id, 1_000L)
                assertEquals(alternate.id, nextCommand().deviceId)
                assertEquals(device.id, nextCommand().deviceId)
                cast.refreshBridge(silent = true)
                cast.refreshBridge(silent = true)
                assertEquals("device_offline", cast.state.value.errorCode)
                cast.selectBridgeDevice(alternate, listOf(local), local.id, 1_000L)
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
                val items = when (path.queryParameter("q")) {
                    "Partial" -> listOf(Artist("partial", "Partial Match", 1, null))
                    longCredit -> if (path.queryParameter("exact") == "true") listOf(Artist("long", longCredit, 1, null)) else emptyList()
                    "STRASSE Name" -> if (path.queryParameter("exact") == "true") {
                        listOf(Artist(id, "Ｓtraße　Name", 1, null))
                    } else List(20) { Artist("partial-$it", "STRASSE Name $it", 1, null) }
                    else -> emptyList()
                }
                json(fixture.gson.toJson(Page(items, items.size, 20, 0)))
            }
            val repository = fixture.repository
            repository.selectLibrary("another-library")
            assertEquals("correct-person", repository.findArtist("STRASSE Name", "lyricist", "track-library", true)?.id)
            assertEquals("other-person", repository.findArtist("STRASSE Name", "lyricist", null, true)?.id)
            assertEquals("long", repository.findArtist(longCredit, "lyricist", "track-library", true)?.id)
            assertNull(repository.findArtist("Partial", "lyricist", "track-library", false))
            assertNull(repository.findArtist(longCredit, "lyricist", "track-library", false))
            assertEquals(4, calls.get())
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
                    "/api/v1/tracks/song/lyrics" -> {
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
                agent.revertDraft("lyrics", 1)
                val lyrics = withTimeout(5_000) { reloads.receive() }
                assertEquals("Restored line", lyrics.lines.single().text)
                assertEquals(lyrics, repository.cachedLyrics(current))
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
        private val server = MockWebServer()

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
        val node = CastNode(id = "node", name = "Node", online = true)
        val device = CastDevice(targetId = "node:speaker", nodeId = "node", id = "speaker", name = "Speaker",
            capabilities = CastCapabilities(canSeek = true, canPause = true))
        val remote = CastPlaybackState(nodeId = "node", targetId = device.targetId, deviceId = device.id, state = "paused")
        fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    }
}
