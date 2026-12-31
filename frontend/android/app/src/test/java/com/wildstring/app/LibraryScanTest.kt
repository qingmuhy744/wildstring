package com.wildstring.app

import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.musicScanTarget
import com.wildstring.app.ui.showLibraryFilter
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class LibraryScanTest {
    @Test fun singleVisibleMusicLibraryOrExplicitSelectionStillRequiresManagement() {
        val local = MusicLibrary("a", "Albums", role = LibraryRole.Manager, displayed = true, storageBackend = "local")
        val other = local.copy(id = "b", role = LibraryRole.Viewer)
        val target = LibraryScan(ScanKind.Music, local.id, local.name)
        val music = MusicState(title = "", tab = "library", kind = "albums", libraries = listOf(local, other))
        assertNull(music.musicScanTarget())
        val selected = music.copy(kind = "tracks", selectedLibraryId = local.id)
        assertEquals(target, selected.musicScanTarget())
        assertNull(selected.copy(catalogAccessDenied = true).musicScanTarget())
        assertNull(selected.copy(selectedLibraryId = other.id).musicScanTarget())
        assertNull(selected.copy(selectedLibraryId = "removed", libraries = listOf(local)).musicScanTarget())
        val single = music.copy(libraries = listOf(local, other.copy(displayed = false)))
        assertEquals(target, single.musicScanTarget())
        assertNull(single.copy(libraries = listOf(local.copy(enabled = false))).musicScanTarget())
        assertNull(single.copy(tab = "books").musicScanTarget())
        assertNull(single.copy(collection = "albums").musicScanTarget())
        val drive = local.copy(storageBackend = "gdrive")
        assertNull(music.copy(libraries = listOf(drive)).musicScanTarget())
        val owner = music.copy(account = Account("owner", "Owner", profile = "owner"))
        assertEquals(target, owner.copy(libraries = listOf(drive)).musicScanTarget())
        for (role in listOf(null, LibraryRole.Viewer, LibraryRole.Contributor, LibraryRole.Editor)) {
            assertNull(owner.copy(libraries = listOf(local.copy(role = role))).musicScanTarget())
        }
    }

    @Test fun onlyLocalBookManagersCanChooseASingleLibraryForScanning() {
        val local = BookLibrary("a", "Books", role = LibraryRole.Manager, storageBackend = "local", displayed = true)
        assertTrue(local.canScan)
        assertTrue(listOf(local).showLibraryFilter)
        for (other in listOf(local.copy(displayed = false), local.copy(storageBackend = "gdrive"),
            local.copy(storageBackend = null), local.copy(role = LibraryRole.Editor), local.copy(role = null))) {
            assertFalse(other.canScan)
            assertFalse(listOf(other).showLibraryFilter)
        }
    }

    @Test fun scanRequestsPinTheTargetAndReadActualOutcomesIncludingHttp200Failures() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val owner = RequestOwner("session")
            val client = OkHttpClient.Builder().addInterceptor(OriginGuard({ server.url("/") }, { owner.profile })).build()
            val api = Retrofit.Builder().baseUrl(server.url("/")).client(client)
                .addConverterFactory(GsonConverterFactory.create(networkGson())).build().create(Api::class.java)
            val reports = listOf(
                Triple(200, """{"status":"completed"}""", ScanResult.Completed),
                Triple(200, """{"status":"completed_with_errors","added_books":3,"updated_books":1,"errors":2}""", ScanResult.Partial),
                Triple(200, """{"status":"failed"}""", ScanResult.Failed),
                Triple(409, """{"detail":"scan_busy"}""", ScanResult.Busy),
                Triple(403, """{"detail":"permission_denied"}""", ScanResult.Denied),
                Triple(404, """{"detail":"library_not_found"}""", ScanResult.Denied),
            )
            for (kind in ScanKind.entries) for ((code, body, expected) in reports) {
                server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                val outcome = when {
                    kind == ScanKind.Music -> expected
                    expected == ScanResult.Completed -> ScanResult.Books(0, 0, 0)
                    expected == ScanResult.Partial -> ScanResult.Books(3, 1, 2)
                    else -> expected
                }
                assertEquals(outcome, api.scanLibrary(LibraryScan(kind, "local", "Library"), owner))
                val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("POST", request.method)
                assertEquals("android", request.getHeader("X-Wildstring-Client"))
                val music = kind == ScanKind.Music
                assertEquals(if (music) "/api/v1/manage/library/scan" else "/api/v1/book-libraries/local/scan", request.path)
                assertEquals(if (music) "local" else null, request.getHeader("X-Wildstring-Library"))
            }
        }
    }
}
