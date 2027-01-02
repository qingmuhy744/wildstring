package com.wildstring.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import com.google.gson.JsonParser
import com.wildstring.app.data.BrowseGroup
import com.wildstring.app.data.BrowseIndex
import com.wildstring.app.data.Page
import com.wildstring.app.data.Playlist
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TrackFavoritesTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun albumAndIndexedSongsShareFavoritesWithThePlayer() {
        AlbumFixture().use { fixture ->
            val first = fixture.tracks.single()
            fixture.tracks = listOf(first) + listOf("海岸线", "入夜以后", "夏末", "半岛来信", "长途列车", "晚风", "向南走")
                .mapIndexed { index, title -> first.copy(id = "other-$index", title = title,
                    trackNumber = index + 2, durationMs = 162000L + index * 13000L, loved = index % 3 == 1) }
            val writes = ConcurrentLinkedQueue<Boolean>()
            val playlist = Playlist("road", "沿途", "manual", 1, fixture.tracks.size, null)
            fixture.handler = { request ->
                val url = request.requestUrl!!
                when {
                    url.encodedPath == "/api/v1/playlists/${playlist.id}/tracks" ->
                        fixture.json(Page(fixture.tracks, fixture.tracks.size, 50, 0))
                    url.encodedPath.endsWith("/browse-index") && url.queryParameter("kind") == "tracks" -> {
                        val groups = listOf("0–9") + ('A'..'Z').map { it.toString() } + "#"
                        fixture.json(BrowseIndex("tracks", fixture.tracks.size, groups.map {
                            if (it == "S") BrowseGroup(it, 0, fixture.tracks.size) else BrowseGroup(it, null, 0)
                        }))
                    }
                    request.method == "PUT" && url.encodedPath == "/api/v1/tracks/${first.id}/favorite" -> {
                        val loved = JsonParser.parseString(request.body.readUtf8()).asJsonObject["loved"].asBoolean
                        writes += loved
                        fixture.tracks = fixture.tracks.map { if (it.id == first.id) it.copy(loved = loved) else it }
                        fixture.json(emptyMap<String, String>())
                    }
                    else -> null
                }
            }
            val vm = fixture.open(compose)
            try {
                compose.runOnIdle { vm.play(listOf(first), autoplay = false) }
                compose.waitUntil(10_000) { vm.state.value.current?.id == first.id }
                val button = compose.onNodeWithTag("track-favorite-0")
                val mark = compose.onNodeWithTag("track-favorite-mark-0", useUnmergedTree = true)
                val more = compose.onNodeWithTag("track-action-0")
                val duration = compose.onNodeWithTag("track-duration-0", useUnmergedTree = true)
                val mini = compose.onNode(hasAnyAncestor(hasTestTag("mini-player-favorite")) and hasClickAction())
                fun checkRow(loved: Boolean) {
                    val action = more.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).getBoundsInRoot()
                    if (duration.isDisplayed()) {
                        mark.assertDoesNotExist()
                        val description = uiString(if (loved) R.string.favorite_remove else R.string.favorite_add)
                        val heart = button.assertContentDescriptionEquals(description).assertHasClickAction()
                            .assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).getBoundsInRoot()
                        assertEquals(duration.getBoundsInRoot().right, heart.left)
                        assertEquals(heart.right, action.left)
                        assertEquals(heart.left, compose.onNodeWithTag("track-duration-header").getBoundsInRoot().right)
                        mini.assertContentDescriptionEquals(description).assertIsDisplayed()
                    } else {
                        button.assertDoesNotExist()
                        if (loved) {
                            val heart = mark.assertHasNoClickAction().assertContentDescriptionEquals(uiString(R.string.favorite_saved))
                                .assertWidthIsEqualTo(14.dp).assertHeightIsEqualTo(14.dp).getBoundsInRoot()
                            assertTrue(heart.right <= action.left)
                        } else mark.assertDoesNotExist()
                    }
                }
                fun toggle(loved: Boolean, fromMini: Boolean = false) {
                    if (duration.isDisplayed()) {
                        if (fromMini) mini.performClick() else button.performClick()
                    } else {
                        more.performClick()
                        val label = uiString(if (loved) R.string.song_like else R.string.song_unlike)
                        compose.onNodeWithTag("song-action-$label").performScrollTo().performClick()
                        Espresso.pressBack()
                        compose.waitUntil(5_000) { !compose.onNodeWithTag("song-actions-sheet").isDisplayed() }
                    }
                    compose.waitUntil(10_000) { vm.state.value.run {
                        pendingFavorites.isEmpty() && current?.loved == loved && tracks.first().loved == loved &&
                            window.trackAt(0)?.loved == loved
                    } }
                    assertEquals(listOf(first.id), vm.state.value.queue.map { it.trackId })
                    checkRow(loved)
                }

                checkRow(false)
                toggle(true)
                auditShot("favorites-album", settle = true)
                compose.runOnIdle { vm.back() }
                compose.waitUntil(10_000) { compose.onNodeWithTag("catalog-tracks").isDisplayed() }
                compose.onNodeWithTag("catalog-tracks").performClick()
                compose.waitUntil(10_000) { vm.state.value.browseIndex != null && !vm.state.value.loading }
                checkRow(true)
                assertTrue(more.getBoundsInRoot().right <= compose.onNodeWithTag("alphabet-rail").getBoundsInRoot().left)
                auditShot("favorites-tracks", settle = true)
                compose.onNodeWithTag("track-cover-0", useUnmergedTree = true).performTouchInput { longClick() }
                compose.onNodeWithTag("catalog-item-0").assertIsOn()
                button.assertDoesNotExist()
                mark.assertDoesNotExist()
                more.assertDoesNotExist()
                if (duration.isDisplayed()) assertEquals(duration.getBoundsInRoot().right,
                    compose.onNodeWithTag("track-duration-header").getBoundsInRoot().right)
                compose.onNodeWithTag("catalog-exit-selection").performClick()
                toggle(false)
                compose.runOnIdle { vm.openPlaylist(playlist) }
                compose.waitUntil(10_000) { vm.state.value.activePlaylist?.id == playlist.id && !vm.state.value.loading }
                checkRow(false)
                toggle(true, fromMini = true)
                assertEquals(listOf(true, false, true), writes.toList())
            } finally {
                compose.runOnIdle {
                    vm.controller?.stop()
                    vm.controller?.clearMediaItems()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }
}
