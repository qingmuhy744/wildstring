package com.wildstring.app

import android.app.Application
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.cast.CastCoordinator
import com.wildstring.app.data.*
import com.wildstring.app.playback.CastSessionBinding
import com.wildstring.app.playback.CastSessionPlayer
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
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
    @Test fun sseReconnectReloadsDevicesAndSessionsWithoutAnEvent() = Fixture().use { fixture ->
        runBlocking {
            val snapshots = AtomicInteger()
            fixture.respond { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/v1/events" -> MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody(": heartbeat\n\n")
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
                val restored = withTimeout(8_000) {
                    cast.state.first { it.bridgeDevices.singleOrNull()?.name == "Speaker 2" }
                }
                assertEquals(2_000L, restored.states[device.targetId]?.positionMs)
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
                suspend fun assertCommand(action: String, position: Long? = null) {
                    val command = withTimeout(5_000) { commands.receive() }
                    assertEquals(device.id, command.deviceId)
                    assertEquals(action, command.action)
                    assertEquals(position, command.positionMs.takeIf { action == "seek" })
                }
                assertCommand("play_queue")
                val player = withContext(Dispatchers.Main) {
                    CastSessionPlayer(local, binding, { systemRequest }) { id -> tracks.firstOrNull { it.id == id } }
                }
                withContext(Dispatchers.Main) {
                    player.updateCastState(cast.state.value)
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

    @Test fun artistNameLookupUsesTheTrackLibraryOnlyInAllLibrariesMode() = Fixture().use { fixture ->
        runBlocking {
            fixture.respond { request ->
                val library = request.getHeader("X-Wildstring-Library")
                val id = if (library == "track-library") "correct-person" else "other-person"
                val path = request.requestUrl!!
                assertEquals("/api/v1/artists", path.encodedPath)
                assertEquals("lyricist", path.queryParameter("role"))
                assertEquals("Same Name", path.queryParameter("q"))
                json(fixture.gson.toJson(Page(listOf(Artist(id, "Same Name", 1, null)), 1, 20, 0)))
            }
            val repository = fixture.repository
            assertEquals("correct-person", repository.findArtist("Same Name", "lyricist", "track-library")?.id)
            assertEquals("other-person", repository.findArtist("Same Name", "lyricist", null)?.id)
            repository.selectLibrary("another-library")
            assertEquals("other-person", repository.findArtist("Same Name", "lyricist", "track-library")?.id)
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
        val device = CastDevice(targetId = "node:speaker", nodeId = "node", id = "speaker", name = "Speaker")
        val remote = CastPlaybackState(nodeId = "node", targetId = device.targetId, deviceId = device.id, state = "paused")
        fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    }
}
