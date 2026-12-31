package com.wildstring.app

import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicViewModel
import java.io.File
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TrackInfoNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun selectedArtistRole(id: String, label: Int) {
        val menu = compose.onNodeWithTag("artist-role-menu")
        if (menu.isDisplayed()) menu.assertTextContains(uiString(label))
        else compose.onNodeWithTag("artist-role-$id").assertIsDisplayed().assertIsSelected()
    }

    @Test fun listenerBrowsesTrackMetadataAndPlaysFilteredWorks() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        Fixture(otherLibrary = true).use { fixture ->
            val address = "http://127.0.0.1:${fixture.server.port}/"
            try {
                val login = compose.runOnIdle {
                    vm.settings.quality(0)
                    vm.settings.appearance("light")
                    vm.connect(address, "listener", "synthetic-password", true)
                }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.librariesSupported && !vm.state.value.loading }
                assertEquals("user", vm.state.value.account?.profile)
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks"); vm.filterSongs(LIBRARY) }
                compose.waitUntil(10_000) { vm.state.value.selectedLibraryId == LIBRARY && !vm.state.value.loading }
                compose.runOnIdle { vm.search(fixture.rich.title) }
                waitForTracks(vm, fixture.rich)
                val queue = vm.state.value.queue
                openTrackInfo(uiString(R.string.track_actions_named, fixture.rich.title))
                assertEquals(queue, vm.state.value.queue)
                compose.onNodeWithText("MP3").performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.track_info_empty)).assertDoesNotExist()
                compose.onNodeWithTag("track-info-more").assertIsDisplayed()
                for (value in listOf("伤感", "华语流行", "海蝶音乐", "HD-001", "2010-04-20", fixture.rich.description)) {
                    compose.onNodeWithText(value).performScrollTo().assertIsDisplayed()
                }
                contributor(R.string.lyricists, "许嵩").performScrollTo().assertIsDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                compose.onNodeWithTag("track-info-sheet").assertDoesNotExist()

                compose.onNodeWithTag("track-title-0", useUnmergedTree = true).performTouchInput { click() }
                waitForPlayback(vm, fixture.rich)
                openTrackInfo()
                compose.onNodeWithText(fixture.rich.description).performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("music-sheet-header").performScrollTo()
                compose.onNodeWithTag("metadata-${uiString(R.string.artists)}").assertDoesNotExist()
                captureBothThemes(vm, "track-info")

                compose.onNodeWithText("伤感").performScrollTo().performClick()
                waitForTracks(vm, fixture.rich, fixture.match)
                assertTagResults()
                assertTrue(fixture.requested("/api/v1/tracks", "tag" to "伤感"))
                compose.waitUntil(10_000) { fixture.requested("/api/v1/browse-index", "tag" to "伤感") }
                captureBothThemes(vm, "tag-filtered-tracks")

                // A catalog Back restores the expanded player and its current song.
                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).assertIsDisplayed()
                openTrackInfo()
                compose.onNodeWithText("伤感").performScrollTo().performClick()
                waitForTracks(vm, fixture.rich, fixture.match)

                compose.onNodeWithTag("track-title-1", useUnmergedTree = true).performTouchInput { click() }
                waitForPlayback(vm, fixture.match)
                assertEquals(listOf(fixture.rich.id, fixture.match.id), vm.state.value.queue.map { it.trackId })
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                compose.onNodeWithTag("catalog-play-all").performClick()
                waitForPlayback(vm, fixture.rich)
                assertEquals(listOf(fixture.rich.id, fixture.match.id), vm.state.value.queue.map { it.trackId })

                openTrackInfo()
                contributor(R.string.lyricists, "许嵩").performScrollTo().performClick()
                waitForTracks(vm, fixture.lyricistWork)
                compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).assertDoesNotExist()
                compose.onNodeWithTag("catalog-metadata-filter").assertDoesNotExist()
                assertEquals("lyricist", vm.state.value.role)
                selectedArtistRole("lyricist", R.string.lyricists)
                assertTrue(fixture.requested("/api/v1/artists", "q" to "许嵩", "role" to "lyricist", "exact" to "true"))
                assertTrue(fixture.requested("/api/v1/artists/xu-song/tracks", "role" to "lyricist"))
                captureBothThemes(vm, "lyricist-works")

                compose.onNode(hasText(uiString(R.string.albums)) and hasClickAction()).performClick()
                compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.albums.size == 1 }
                selectedArtistRole("lyricist", R.string.lyricists)
                assertTrue(fixture.requested("/api/v1/artists/xu-song/albums", "role" to "lyricist"))
                compose.onNode(hasText(uiString(R.string.tracks)) and hasClickAction()).performClick()
                waitForTracks(vm, fixture.lyricistWork)
                val roles = compose.onNodeWithTag("artist-role-menu")
                if (roles.isDisplayed()) {
                    roles.performClick()
                    compose.onNodeWithTag("artist-role-option-composer").performScrollTo().performClick()
                } else compose.onNodeWithTag("artist-role-composer").performScrollTo().performClick()
                waitForTracks(vm, fixture.rich)
                selectedArtistRole("composer", R.string.composers)
                assertTrue(fixture.requested("/api/v1/artists/xu-song/tracks", "role" to "composer"))

                compose.onNodeWithContentDescription(uiString(R.string.back_previous)).performClick()
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                assertTagResults()
                compose.onNodeWithTag("catalog-metadata-filter").performClick()
                waitForTracks(vm, fixture.rich, fixture.match, fixture.lyricistWork)
                compose.onNodeWithTag("catalog-metadata-filter").assertDoesNotExist()
                openTrackInfo(uiString(R.string.track_actions_named, fixture.rich.title))
                compose.onNodeWithText("华语流行").performScrollTo().performClick()
                waitForTracks(vm, fixture.rich)
                assertTrue(fixture.requested("/api/v1/tracks", "genre" to "华语流行", "tag" to null))
                openTrackInfo(uiString(R.string.track_actions_named, fixture.rich.title))
                compose.onNodeWithText("海蝶音乐").performScrollTo().performClick()
                compose.waitUntil(10_000) { vm.state.value.labelFilter == "海蝶音乐" }
                waitForTracks(vm, fixture.rich)
                assertTrue(fixture.requested("/api/v1/tracks", "label" to "海蝶音乐", "genre" to null))
                compose.onNodeWithTag("catalog-metadata-filter").performClick()
                waitForTracks(vm, fixture.rich, fixture.match, fixture.lyricistWork)

                openTrackInfo(uiString(R.string.track_actions_named, fixture.lyricistWork.title))
                compose.onNodeWithText(uiString(R.string.track_info_empty)).assertIsDisplayed()
                val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)
                compose.onNodeWithContentDescription(uiString(R.string.info_copy_song)).assertIsDisplayed().performClick()
                assertEquals(fixture.lyricistWork.title, compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() })
                compose.onNodeWithContentDescription(uiString(R.string.info_copy_artist)).assertIsDisplayed().performClick()
                assertEquals(fixture.lyricistWork.artist, compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() })
                compose.onNodeWithTag("header-album").assertHasNoClickAction()
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                compose.runOnIdle { vm.openTagFilter("无匹配") }
                compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.total == 0 }
                compose.onNodeWithText(uiString(R.string.catalog_no_matches)).assertIsDisplayed()
                compose.onNodeWithTag("catalog-play-all").assertIsNotEnabled()
                compose.onNodeWithTag("catalog-metadata-filter").performClick()
                waitForTracks(vm, fixture.rich, fixture.match, fixture.lyricistWork)
            } finally {
                compose.runOnIdle { vm.controller?.stop(); vm.controller?.clearMediaItems(); vm.repository.session.invalidate() }
            }
        }
    }

    @Test fun alpha11MetadataIsPlainAndCrossLibraryContributorUsesTrackLibrary() {
        checkPlainMetadata(supported = false, longValues = false)
    }

    @Test fun outOfRangeMetadataIsPlainOnCapableServers() {
        checkPlainMetadata(supported = true, longValues = true)
    }

    @Test fun smartPlaylistEditorKeepsSimpleRulesAcrossModes() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        Fixture().use { fixture ->
            try {
                val login = compose.runOnIdle {
                    vm.settings.appearance("light")
                    vm.connect("http://127.0.0.1:${fixture.server.port}/", "listener", "synthetic-password", true)
                }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                compose.runOnIdle { vm.navigate("library"); vm.kind("playlists") }
                openNewSmartPlaylist()
                val tag = compose.onNodeWithTag("playlist-rule-tag")
                val genre = compose.onNodeWithTag("playlist-rule-genre")
                tag.performScrollTo().performTextInput("Live acoustic")
                genre.performScrollTo().performTextInput("Folk rock")
                compose.onNodeWithTag("playlist-advanced").performScrollTo().performClick()
                val json = compose.onNodeWithTag("playlist-rule-json")
                json.assertTextContains("Live acoustic", substring = true).assertTextContains("Folk rock", substring = true)
                compose.onNodeWithTag("playlist-advanced").performScrollTo().performClick()
                tag.assertTextContains("Live acoustic")
                genre.assertTextContains("Folk rock")
                captureBothThemes(vm, "smart-playlist-editor")
                compose.onNodeWithTag("playlist-advanced").performScrollTo().performClick()
                json.performTextReplacement("""{"any":[{"contains":{"tag":"Live acoustic"}}],"sort":"title"}""")
                // Wait for the dialog's IME resize and caret auto-scroll before scrolling to the hint.
                compose.waitForIdle()
                InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 5_000)
                compose.onNodeWithText(uiString(R.string.pl_tools_simple_mode_unavailable)).performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("playlist-advanced").assertIsNotEnabled()
                closePlaylistEditor()
            } finally {
                compose.runOnIdle {
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    @Test fun legacySmartPlaylistEditorHidesRichFieldsAndPreservesDefinitions() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        Fixture(supported = false).use { fixture ->
            try {
                val login = compose.runOnIdle {
                    vm.settings.appearance("light")
                    vm.connect("http://127.0.0.1:${fixture.server.port}/", "listener", "synthetic-password", true)
                }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                assertFalse(vm.state.value.supportsRichMetadataFilters)
                compose.runOnIdle { vm.navigate("library"); vm.kind("playlists") }
                openNewSmartPlaylist()
                compose.onNodeWithTag("playlist-rule-tag").assertDoesNotExist()
                compose.onNodeWithTag("playlist-rule-genre").assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.pl_tools_artist_contains)).assertIsDisplayed()
                captureBothThemes(vm, "smart-playlist-alpha11")

                val advanced = compose.onNodeWithTag("playlist-advanced")
                advanced.performScrollTo().performClick()
                val json = compose.onNodeWithTag("playlist-rule-json")
                val definition = """{"all":[{"contains":{"tag":"Live"}},{"contains":{"genre":"Folk"}}],"sort":"lastPlayed","order":"asc","limit":100}"""
                json.performTextReplacement(definition)
                advanced.performScrollTo().performClick()
                compose.onNodeWithTag("playlist-rule-tag").assertDoesNotExist()
                compose.onNodeWithTag("playlist-rule-genre").assertDoesNotExist()
                advanced.performScrollTo().performClick()
                json.assertTextContains(definition)
                closePlaylistEditor()
            } finally {
                compose.runOnIdle {
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    @Test fun musicSheetsKeepOriginAndPlaybackAcrossArtistSelection() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        Fixture(console = true).use { fixture ->
            val prior = vm.settings.state.value
            try {
                val address = fixture.server.url("/").toString()
                val login = compose.runOnIdle {
                    vm.connect(address, "editor", "synthetic-password", true)
                }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.loading }
                compose.runOnIdle {
                    vm.settings.interfaceAnimations(true)
                    vm.navigate("library")
                    vm.kind("albums")
                }
                compose.waitUntil(15_000) { vm.state.value.albums.firstOrNull()?.id == "album-one" && !vm.state.value.loading }
                compose.onNodeWithTag("album-cover-0", true).performTouchInput { longClick() }
                fun header() {
                    val cover = compose.onNodeWithTag("music-sheet-cover", true).getBoundsInRoot()
                    assertEquals(64f, (cover.right - cover.left).value, 1f)
                    assertEquals(64f, (cover.bottom - cover.top).value, 1f)
                    val title = compose.onNodeWithTag("music-sheet-title").getBoundsInRoot()
                    assertEquals(78f, (title.left - cover.left).value, 1f)
                }
                header()
                captureBothThemes(vm, "album-actions")
                compose.onNodeWithContentDescription(uiString(R.string.album_actions_close)).performClick()
                compose.runOnIdle { vm.openPlaylist(fixture.playlist) }
                compose.waitUntil(15_000) { !vm.state.value.loading && vm.state.value.tracks.firstOrNull()?.id == fixture.duet.id }
                openTrackInfo(uiString(R.string.track_actions_named, fixture.minimal.title))
                header()
                compose.onNodeWithTag("metadata-${uiString(R.string.artists)}").assertDoesNotExist()
                compose.onNodeWithTag("header-artist").assertHasClickAction()
                compose.onNodeWithTag("header-album").assertHasClickAction()
                captureBothThemes(vm, "track-info-minimal")
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                val menu = uiString(R.string.track_actions_named, fixture.duet.title)
                openTrackInfo(menu)
                compose.onNodeWithText(uiString(R.string.track_info_credit)).assertIsDisplayed()
                compose.onNodeWithText(fixture.duet.artistCredit).assertIsDisplayed()
                fixture.duet.artists.forEach { contributor(R.string.artists, it).performScrollTo().assertIsDisplayed() }
                contributor(R.string.vocalists, "许嵩").assertHasClickAction()
                contributor(R.string.arrangers, "林川").assertHasClickAction()
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                openTrackInfo(menu)
                compose.onNodeWithTag("track-info-more").assertIsDisplayed().performClick()
                header()
                fun action(label: Int) = compose.onNodeWithTag("song-action-${uiString(label)}")
                action(R.string.track_select_multiple).assertIsDisplayed()
                action(R.string.track_info).assertHasClickAction()
                captureBothThemes(vm, "song-catalog")
                action(R.string.playlist_remove_track).performScrollTo().performClick()
                compose.onNodeWithText(uiString(R.string.song_remove_confirm, fixture.duet.title, fixture.playlist.name))
                    .assertIsDisplayed()
                compose.onNodeWithText(uiString(R.string.cancel)).performClick()
                assertFalse(fixture.removed())
                compose.onNodeWithContentDescription(uiString(R.string.track_actions_close)).performClick()
                compose.waitUntil(10_000) { vm.controller != null }
                compose.runOnIdle { vm.play(listOf(fixture.duet), autoplay = false) }
                compose.waitUntil(15_000) { vm.state.value.current?.id == fixture.duet.id }
                compose.onNodeWithTag("mini-player-open").performClick()
                compose.onNodeWithTag("player-artists").performClick()
                fixture.duet.artists.forEach { name ->
                    compose.onNode(hasText(name) and hasAnyAncestor(isPopup())).assertIsDisplayed().assertHasClickAction()
                }
                androidx.test.espresso.Espresso.pressBack()
                val phone = !compose.onNodeWithTag("music-sleep-timer").isDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).performClick()
                action(R.string.track_select_multiple).assertDoesNotExist()
                action(R.string.playlist_remove_track).assertDoesNotExist()
                if (phone) {
                    action(R.string.lyrics_refresh).assertDoesNotExist()
                    action(R.string.play_next).assertDoesNotExist()
                    val shortcuts = listOf(R.string.playlist_add, R.string.ws_app_offline_save, R.string.lyrics_view, R.string.sleep_timer)
                        .map { action(it).assertIsDisplayed().getBoundsInRoot() }
                    val first = shortcuts.first()
                    shortcuts.forEach {
                        assertEquals(first.top, it.top)
                        assertEquals((first.right - first.left).value, (it.right - it.left).value, 1f)
                        assertTrue((it.right - it.left).value >= 48 && (it.bottom - it.top).value >= 48)
                    }
                    val favorite = action(R.string.song_like).assertIsNotSelected().getBoundsInRoot()
                    assertTrue(favorite.left >= compose.onNodeWithTag("music-sheet-title").getBoundsInRoot().right)
                    assertTrue(favorite.right <= compose.onNodeWithContentDescription(uiString(R.string.track_actions_close)).getBoundsInRoot().left)
                } else {
                    header()
                    action(R.string.lyrics_refresh).assertIsDisplayed()
                }
                action(R.string.song_like).performClick()
                compose.waitUntil(10_000) { vm.state.value.current?.loved == true && vm.state.value.pendingFavorites.isEmpty() }
                action(R.string.song_unlike).assertIsSelected()
                captureBothThemes(vm, "song-player")
                val top = compose.onNodeWithTag("music-sheet-title").fetchSemanticsNode().positionOnScreen
                if (phone) {
                    action(R.string.song_playback_tools).performScrollTo().performClick()
                    for (label in listOf(R.string.play_next, R.string.queue_add, R.string.player_landscape_enter, R.string.song_gain)) {
                        action(label).performScrollTo().assertIsDisplayed()
                    }
                    assertEquals(top, compose.onNodeWithTag("music-sheet-title").fetchSemanticsNode().positionOnScreen)
                    captureBothThemes(vm, "song-playback-tools")
                    compose.waitForKeyWindow(compose.onNodeWithTag("music-sheet-title"))
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_ESCAPE)
                    action(R.string.song_manage).performScrollTo().performClick()
                    for (label in listOf(R.string.lyrics_refresh, R.string.track_edit, R.string.lyrics_edit_timing)) {
                        action(label).performScrollTo().assertIsDisplayed()
                    }
                    assertEquals(top, compose.onNodeWithTag("music-sheet-title").fetchSemanticsNode().positionOnScreen)
                    captureBothThemes(vm, "song-manage")
                    androidx.test.espresso.Espresso.pressBack()
                    action(R.string.song_manage).assertIsDisplayed()
                }
                action(R.string.open_artist).performScrollTo().performClick()
                compose.onNodeWithTag("artist-back").assertIsDisplayed()
                assertEquals(top, compose.onNodeWithTag("music-sheet-title").fetchSemanticsNode().positionOnScreen)
                fixture.duet.artists.forEach { compose.onNode(hasText(it) and hasClickAction() and hasAnyAncestor(hasTestTag("artist-picker"))).assertIsDisplayed() }
                captureBothThemes(vm, "song-artists")
                androidx.test.espresso.Espresso.pressBack()
                compose.onNodeWithTag("artist-picker").assertDoesNotExist()
                action(R.string.open_artist).assertIsDisplayed()
                compose.onNodeWithContentDescription(uiString(R.string.track_actions_close)).performClick()
                compose.onNodeWithContentDescription(uiString(R.string.player_collapse)).performClick()
                openTrackInfo(menu)
                compose.onNodeWithText(uiString(R.string.song_unlike)).assertIsSelected().performClick()
                compose.waitUntil(10_000) { vm.state.value.current?.loved == false && vm.state.value.pendingFavorites.isEmpty() }
                compose.onNodeWithText(uiString(R.string.song_like)).assertIsNotSelected()
                compose.onNodeWithTag("track-info-more").assertIsDisplayed().performClick()
                action(R.string.playlist_remove_track).performScrollTo().performClick()
                compose.onNodeWithText(uiString(R.string.queue_remove)).performClick()
                compose.waitUntil(10_000) { fixture.removed() }
            } finally {
                compose.runOnIdle {
                    vm.controller?.stop()
                    vm.settings.interfaceAnimations(prior.interfaceAnimations)
                    vm.settings.appearance(prior.appearance)
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    private fun openNewSmartPlaylist() {
        compose.onNodeWithContentDescription(uiString(R.string.playlist_new)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("playlist-smart").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("playlist-smart").performClick()
    }

    private fun closePlaylistEditor() {
        compose.onNode(hasAnyAncestor(hasTestTag("feature-playlist")) and hasContentDescription(uiString(R.string.back)))
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText(uiString(R.string.books_discard_edits)).assertIsDisplayed()
        compose.onNodeWithText(uiString(R.string.books_discard)).performClick()
        compose.onNodeWithTag("feature-playlist").assertDoesNotExist()
    }

    private fun checkPlainMetadata(supported: Boolean, longValues: Boolean) {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        Fixture(supported, longValues, otherLibrary = true).use { fixture ->
            try {
                val login = compose.runOnIdle {
                    vm.settings.appearance("light")
                    vm.connect("http://127.0.0.1:${fixture.server.port}/", "listener", "synthetic-password", true)
                }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.librariesSupported && !vm.state.value.loading }
                assertEquals(supported, vm.state.value.supportsRichMetadataFilters)
                assertNull(vm.state.value.selectedLibraryId)
                compose.runOnIdle { vm.search(fixture.rich.title) }
                waitForTracks(vm, fixture.rich)
                openTrackInfo(uiString(R.string.track_actions_named, fixture.rich.title))
                for (value in listOf(fixture.rich.tags.single(), fixture.rich.genres.single(), requireNotNull(fixture.rich.label))) {
                    compose.onNode(hasText(value) and !hasClickAction()).performScrollTo().assertIsDisplayed()
                    compose.onNode(hasText(value) and hasClickAction()).assertDoesNotExist()
                }
                captureBothThemes(vm, if (supported) "track-info-long-metadata" else "track-info-alpha11")
                compose.onNodeWithContentDescription(uiString(R.string.close)).performClick()
                compose.runOnIdle { vm.play(listOf(fixture.rich), autoplay = false) }
                compose.waitUntil(10_000) { vm.state.value.current?.id == fixture.rich.id }
                compose.runOnIdle { vm.navigate("library"); vm.kind("tracks"); vm.filterSongs(OTHER_LIBRARY) }
                compose.waitUntil(10_000) {
                    vm.state.value.selectedLibraryId == OTHER_LIBRARY && !vm.state.value.loading
                }
                compose.onNodeWithTag("mini-player-open").performClick()
                openTrackInfo()
                contributor(R.string.lyricists, "许嵩").performScrollTo().performClick()
                waitForTracks(vm, fixture.lyricistWork)
                assertEquals("xu-song", vm.state.value.collectionId)
                assertEquals(OTHER_LIBRARY, vm.state.value.selectedLibraryId)
                assertTrue(fixture.requested("/api/v1/artists/xu-song/tracks", "role" to "lyricist"))
                compose.waitUntil(10_000) { fixture.requested("/api/v1/browse-index", "artist_id" to "xu-song") }
                assertTrue(fixture.requested("/api/v1/artists", "q" to "许嵩", "role" to "lyricist",
                    "exact" to "true".takeIf { supported }))
            } finally {
                compose.runOnIdle {
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }

    private fun assertTagResults() {
        compose.onNodeWithTag("track-info-sheet").assertDoesNotExist()
        compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).assertDoesNotExist()
        compose.onNodeWithTag("catalog-metadata-filter").assertTextContains(uiString(R.string.track_info_filter_tag, "伤感"))
        compose.onNodeWithTag("catalog-play-all").assertIsEnabled()
    }

    private fun waitForTracks(vm: MusicViewModel, vararg tracks: Track) {
        compose.waitUntil(10_000) { !vm.state.value.loading && vm.state.value.tracks.map { it.id } == tracks.map { it.id } }
        compose.waitForIdle()
        compose.onNodeWithTag("track-title-0", useUnmergedTree = true).assertTextEquals(tracks.first().title)
    }

    private fun waitForPlayback(vm: MusicViewModel, track: Track) {
        compose.waitUntil(15_000) { vm.state.value.playing && vm.state.value.current?.id == track.id }
        compose.onNodeWithContentDescription(uiString(R.string.current_track_actions)).assertIsDisplayed()
        // Keep the same track selected while inspecting the sheets and taking screenshots.
        compose.runOnIdle { vm.controller!!.pause() }
    }

    private fun openTrackInfo(menu: String? = null) {
        if (menu == null) compose.onNodeWithTag("player-info").performClick()
        else {
            compose.onNodeWithContentDescription(menu).performClick()
            compose.onNodeWithText(uiString(R.string.track_info)).performScrollTo().performClick()
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("track-info-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("song-actions-sheet").assertDoesNotExist()
    }

    private fun contributor(label: Int, name: String) =
        compose.onNode(hasText(name) and hasClickAction() and hasAnyAncestor(hasTestTag("metadata-${uiString(label)}")))

    private fun captureBothThemes(vm: MusicViewModel, name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        directory.mkdirs()
        for (theme in listOf("light", "dark")) {
            compose.runOnIdle { vm.settings.appearance(theme) }
            compose.onNodeWithTag("appearance-$theme").assertExists()
            instrumentation.uiAutomation.waitForIdle(350, 5_000)
            // System bar appearance animates separately from Compose.
            android.os.SystemClock.sleep(350)
            val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            File(directory, "$name-$theme.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        compose.runOnIdle { vm.settings.appearance("light") }
    }

    private class Fixture(
        private val supported: Boolean = true,
        longValues: Boolean = false,
        private val otherLibrary: Boolean = false,
        private val console: Boolean = false,
    ) : AutoCloseable {
        val server = MockWebServer()
        private val requests = ConcurrentLinkedQueue<RecordedRequest>()
        private val gson = Gson()
        private val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
        val rich = Track("rich", "半城烟沙", listOf("许嵩"), "半城烟沙", 12000, format = "mp3",
            albumId = "album-one", libraryId = LIBRARY, tags = listOf("伤感"), genres = listOf("华语流行"),
            lyricists = listOf("许嵩"), composers = listOf("许嵩"), label = "海蝶音乐", catalogNumber = "HD-001",
            releaseDate = "2010-04-20", description = "用笛声和弦乐铺陈的古风歌曲。").let { track ->
            if (longValues) track.copy(tags = listOf("🎵".repeat(129)), genres = listOf("流派".repeat(65)),
                label = "唱片厂牌".repeat(65)) else track
        }
        val match = Track("match", "一场旧梦", listOf("陈舟"), "记忆中的夏天", 12000, format = "mp3",
            libraryId = LIBRARY, tags = listOf("伤感"))
        val lyricistWork = Track("work", "山水之间", listOf("合成艺人"), "雨后", 12000, libraryId = LIBRARY)
        val playlist = Playlist("evening", "夜间公路", "manual", 3, 2, "duet")
        val duet = rich.copy(id = "duet", title = "落日之后", artists = listOf("许嵩", "林川", "叶青"),
            artistCredit = "许嵩与朋友们", vocalists = listOf("许嵩"), arrangers = listOf("林川"))
        val minimal = Track("minimal", "公路之歌", listOf("痛仰乐队"), "不要停止我的音乐", 12000,
            albumId = "album-one", releaseDate = "2008")
        private val tracks = if (console) listOf(duet, minimal) else listOf(rich, match, lyricistWork)
        fun removed() = requests.any { it.method == "DELETE" && it.requestUrl!!.encodedPath == "/api/v1/playlists/evening/tracks/duet" }

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    val url = request.requestUrl!!
                    val role = url.queryParameter("role")
                    fun json(value: Any) = MockResponse().setHeader("Content-Type", "application/json").setBody(gson.toJson(value))
                    fun page(items: List<Any>): MockResponse {
                        val limit = url.queryParameter("limit")?.toInt() ?: 50
                        val offset = url.queryParameter("offset")?.toInt() ?: 0
                        return json(Page(items.drop(offset).take(limit), items.size, limit, offset))
                    }
                    val filtered = when {
                        url.queryParameter("tag") == "伤感" -> listOf(rich, match)
                        url.queryParameter("tag") == "无匹配" -> emptyList()
                        url.queryParameter("q") == rich.title || url.queryParameter("genre") == "华语流行" ||
                            url.queryParameter("label") == "海蝶音乐" -> listOf(rich)
                        role == "lyricist" -> listOf(lyricistWork)
                        role == "composer" -> listOf(rich)
                        else -> tracks
                    }
                    val library = request.getHeader("X-Wildstring-Library")
                    if (library != LIBRARY && (url.encodedPath.startsWith("/api/v1/artists/xu-song/") ||
                            url.queryParameter("artist_id") == "xu-song")) {
                        return json(mapOf("detail" to "artist_not_found")).setResponseCode(404)
                    }
                    return when (val path = url.encodedPath) {
                        "/api/v1/auth/login" -> json(emptyMap<String, String>())
                            .setHeader("Set-Cookie", "wildstring_session=rich-fixture; Path=/; HttpOnly")
                        "/api/v1/auth/status" -> {
                            val authenticated = request.getHeader("Cookie") != null
                            val body = gson.toJsonTree(AuthStatus(true, authenticated, Account("rich-listener", "listener", "user"),
                                capabilities = listOf("rich_metadata_filters"))).asJsonObject
                            if (!supported || !authenticated) body.remove("capabilities")
                            json(body)
                        }
                        "/api/v1/libraries" -> json(buildList {
                            add(MusicLibrary(LIBRARY, "测试曲库", role = if (console) LibraryRole.Editor else LibraryRole.Viewer, displayed = true))
                            if (otherLibrary) add(MusicLibrary(OTHER_LIBRARY, "另一曲库", role = LibraryRole.Viewer, displayed = true))
                        })
                        "/api/v1/tracks" -> page(if (library == OTHER_LIBRARY) emptyList() else filtered)
                        "/api/v1/browse-index" -> json(BrowseIndex("tracks", filtered.size,
                            (listOf("0–9") + ('A'..'Z').map(Char::toString) + "#").map { key ->
                                if (key == "#" && filtered.isNotEmpty()) BrowseGroup(key, 0, filtered.size) else BrowseGroup(key, null, 0)
                            }))
                        "/api/v1/artists" -> if (role == "lyricist" && url.queryParameter("q") == "许嵩") {
                            val id = if (request.getHeader("X-Wildstring-Library") == LIBRARY) "xu-song" else "same-name"
                            if (supported && url.queryParameter("exact") != "true") {
                                page(List(20) { Artist("partial-$it", "许嵩 $it", 1, null) })
                            } else page(listOf(Artist(id, "许嵩", 1, null)))
                        } else page(emptyList())
                        "/api/v1/artists/xu-song/tracks" -> page(if (role in listOf("lyricist", "composer")) filtered else emptyList())
                        "/api/v1/artists/xu-song/albums" -> page(
                            if (role == "lyricist") listOf(Album("lyricist-album", "雨后", listOf("合成艺人"), 1, null))
                            else emptyList(),
                        )
                        "/api/v1/albums" -> page(if (console) listOf(Album("album-one", "不要停止我的音乐", listOf("痛仰乐队"), 10, "minimal")) else emptyList())
                        "/api/v1/playlists" -> page(emptyList())
                        "/api/v1/playlists/evening" -> json(playlist)
                        "/api/v1/playlists/evening/tracks" -> page(tracks)
                        "/api/v1/playlists/evening/tracks/duet", "/api/v1/tracks/duet/favorite" -> MockResponse().setResponseCode(200)
                        else -> when {
                            path.endsWith("/stream") -> audioStreamFixture(request, audio, "audio/mpeg", "\"rich-fixture\"")
                            path.endsWith("/lyrics") -> json(Lyrics())
                            path.startsWith("/api/v1/tracks/") && path.count { it == '/' } == 4 ->
                                tracks.firstOrNull { it.id == path.substringAfterLast('/') }?.let(::json) ?: MockResponse().setResponseCode(404)
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
        }

        fun requested(path: String, vararg parameters: Pair<String, String?>) = requests.any { request ->
            val url = request.requestUrl!!
            url.encodedPath == path && request.getHeader("X-Wildstring-Library") == LIBRARY &&
                parameters.all { (key, value) -> url.queryParameter(key) == value }
        }

        override fun close() = server.close()
    }

    private companion object {
        const val LIBRARY = "fixture-library"
        const val OTHER_LIBRARY = "other-library"
    }
}
