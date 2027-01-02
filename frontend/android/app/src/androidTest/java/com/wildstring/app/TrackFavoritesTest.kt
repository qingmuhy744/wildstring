package com.wildstring.app

import android.graphics.Color
import android.os.Build
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.espresso.Espresso
import com.google.gson.JsonParser
import com.wildstring.app.data.BrowseGroup
import com.wildstring.app.data.BrowseIndex
import com.wildstring.app.data.Page
import com.wildstring.app.data.Playlist
import com.wildstring.app.ui.designsystem.WildStringColors
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TrackFavoritesTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    // A clipped page leaves a flat band above its glow. A missing dock fade exposes the title below.
    @Test fun systemBarsContinueTheCatalogAndHideTracksBelowTheDock() {
        AlbumFixture().use { fixture ->
            val first = fixture.tracks.single()
            fixture.tracks = List(48) { first.copy(id = "track-$it", title = "回望海岸线 $it") }
            val vm = fixture.open(compose)
            try {
                compose.runOnIdle {
                    vm.play(fixture.tracks.take(1), autoplay = false)
                    vm.back()
                }
                compose.waitUntil(10_000) { compose.onNodeWithTag("catalog-tracks").isDisplayed() }
                compose.onNodeWithTag("catalog-tracks").performClick()
                compose.waitUntil(10_000) {
                    compose.onNodeWithTag("playback-slot").isDisplayed() && compose.onNodeWithTag("track-cover-0", true).isDisplayed()
                }
                val insets = compose.runOnIdle {
                    checkNotNull(ViewCompat.getRootWindowInsets(compose.activity.window.decorView))
                        .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                }
                fun bounds(tag: String) = compose.onNodeWithTag(tag, true).fetchSemanticsNode().boundsInRoot
                val rail = if (compose.onNodeWithTag("navigation-rail").isDisplayed()) bounds("navigation-rail") else null
                val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
                assertTrue(bounds("music-open-search").top >= insets.top)
                assertTrue(bounds("playback-slot").bottom <= root.bottom - insets.bottom)
                if (rail != null) {
                    assertEquals(0f, rail.top, 1f)
                    assertTrue(bounds("nav-search").top >= insets.top)
                    assertTrue(bounds("rail-settings").bottom <= root.bottom - insets.bottom)
                } else assertTrue(bounds("bottom-navigation").bottom <= root.bottom - insets.bottom)

                // Move a known title under the gesture area so a blank list cannot pass the pixel check.
                val list = compose.onNodeWithTag("catalog-list").performScrollToIndex(25)
                val y = root.bottom.toInt() - maxOf(1, insets.bottom / 2)
                val scroll = bounds("track-title-24").center.y - y
                list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, scroll)) }
                compose.waitForIdle()
                fun delta(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)),
                    abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
                for (theme in listOf("light", "dark")) {
                    val dark = theme == "dark"
                    compose.runOnIdle { vm.settings.appearance(theme) }
                    compose.onNodeWithTag("appearance-$theme").assertIsDisplayed()
                    compose.runOnIdle {
                        val window = compose.activity.window
                        if (Build.VERSION.SDK_INT >= 29) {
                            assertFalse(window.isNavigationBarContrastEnforced)
                            assertFalse(window.isStatusBarContrastEnforced)
                        }
                        val controller = WindowCompat.getInsetsController(window, window.decorView)
                        assertEquals(!dark, controller.isAppearanceLightStatusBars)
                        assertEquals(!dark, controller.isAppearanceLightNavigationBars)
                    }
                    val colors = WildStringColors.materialScheme(dark)
                    val paper = colors.background.toArgb()
                    val image = compose.onRoot().captureToImage().asAndroidBitmap()
                    if (insets.top > 0) {
                        val left = rail?.right?.toInt() ?: insets.left
                        val x = left + (image.width - left) / 5
                        val above = image.getPixel(x, insets.top - 1)
                        assertTrue("Missing $theme glow behind status bar", delta(above, paper) > 2)
                        assertTrue("Seam below $theme status bar", delta(above, image.getPixel(x, insets.top)) <= 1)
                        if (rail != null) assertEquals(colors.surfaceContainerLow.toArgb(),
                            image.getPixel(rail.center.x.toInt(), insets.top - 1))
                    }
                    val title = bounds("track-title-24")
                    assertTrue("Expected title behind the dock at $y, got $title", title.top <= y && title.bottom > y)
                    val contrast = (title.left.toInt() until title.right.toInt()).maxOf { delta(image.getPixel(it, y), paper) }
                    assertTrue("Title visible under the $theme dock, channel difference $contrast", contrast <= 2)
                    // The system strip can be opaque while glyphs still bleed through the player glass.
                    val slot = bounds("playback-slot")
                    val offset = title.center.y - slot.center.y
                    list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, offset)) }
                    compose.waitForIdle()
                    val moved = bounds("track-title-24")
                    assertEquals(slot.center.y, moved.center.y, 1f)
                    val after = compose.onRoot().captureToImage().asAndroidBitmap()
                    val overlap = slot.intersect(moved)
                    assertTrue("Missing intersection between player and title", !overlap.isEmpty)
                    val changed = (overlap.top.toInt() until overlap.bottom.toInt()).maxOf { row ->
                        (overlap.left.toInt() until overlap.right.toInt()).maxOf { x ->
                            delta(image.getPixel(x, row), after.getPixel(x, row))
                        }
                    }
                    after.recycle()
                    image.recycle()
                    assertEquals("List visible inside the $theme player", 0, changed)
                    list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, -offset)) }
                    compose.waitForIdle()
                }
                list.performScrollToIndex(fixture.tracks.size)
                assertTrue(bounds("track-action-47").bottom <= bounds("playback-slot").top)
                compose.onNodeWithTag("nav-search").performClick()
                compose.waitUntil(10_000) { compose.onNodeWithTag("catalog-search").isDisplayed() }
                assertTrue(bounds("catalog-search").top >= insets.top)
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
