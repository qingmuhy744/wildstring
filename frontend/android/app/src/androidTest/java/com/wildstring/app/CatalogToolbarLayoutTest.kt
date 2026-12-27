package com.wildstring.app

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.ui.CatalogToolbar
import com.wildstring.app.ui.CollectionRequest
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.lightColors
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Verify actual text layout and action bounds at phone widths, not only semantics. */
class CatalogToolbarLayoutTest {
    @get:Rule val compose = createComposeRule()
    private val state = mutableStateOf(MusicState(kind = "tracks", sort = "name", total = 28))
    private var played = 0
    private var downloaded = 0

    private fun show(width: Int, scale: Float = 1f) {
        var expectedPixels = 0
        compose.setContent {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val density = LocalDensity.current
                // A phone CI emulator can also exercise a 700dp component by
                // scaling its density; never silently clip the requested width.
                val previewDensity = minOf(density.density, (constraints.maxWidth - 2).coerceAtLeast(1).toFloat() / width)
                SideEffect { expectedPixels = (width * previewDensity).roundToInt() }
                CompositionLocalProvider(LocalDensity provides Density(previewDensity, scale)) {
                    MaterialTheme(colorScheme = lightColors) {
                        Surface(Modifier.width(width.dp).testTag("toolbar-preview")) {
                            CatalogToolbar(state.value, play = { played++ }, sort = { state.value = state.value.copy(sort = it) },
                                reverse = { state.value = state.value.copy(order = if (state.value.order == "asc") "desc" else "asc") },
                                multi = {}, download = { downloaded++ }, edit = {}, order = {}, delete = {})
                        }
                    }
                }
            }
        }
        val actualPixels = compose.onNodeWithTag("toolbar-preview").fetchSemanticsNode().size.width
        assertEquals("The requested viewport must not be clipped", expectedPixels, actualPixels)
    }

    private fun assertCountIsComplete(alignedWith: String? = "catalog-play-all") {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("catalog-count").assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(1, layouts.single().lineCount)
        assertFalse("Count must not be clipped or ellipsized", layouts.single().hasVisualOverflow)
        assertFalse(layouts.single().isLineEllipsized(0))
        if (alignedWith != null) {
            val count = compose.onNodeWithTag("catalog-count").fetchSemanticsNode().boundsInRoot
            val control = compose.onNodeWithTag(alignedWith).fetchSemanticsNode().boundsInRoot
            assertEquals("Count stays vertically centered next to $alignedWith", control.center.y, count.center.y, 1f)
        }
    }

    private fun assertControlsInsideToolbar(playInMenu: Boolean = false) {
        val parent = compose.onNodeWithTag("catalog-toolbar").getUnclippedBoundsInRoot()
        if (playInMenu) compose.onNodeWithTag("catalog-play-all").assertDoesNotExist()
        val tags = listOfNotNull("catalog-play-all".takeUnless { playInMenu }, "catalog-sort") +
            listOfNotNull("catalog-count".takeUnless { state.value.collection == "albums" }) +
            listOfNotNull("album-download".takeIf { state.value.collection == "albums" },
                "catalog-more".takeIf { state.value.collection != null && state.value.collection != "albums" })
        for (tag in tags) {
            val node = compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag left edge", node.left >= parent.left)
            assertTrue("$tag right edge", node.right <= parent.right)
            assertTrue("$tag bottom edge", node.bottom <= parent.bottom)
        }
    }

    private fun capture(name: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: context.getExternalFilesDir(null)!!
        directory.mkdirs()
        File(directory, name).outputStream().use {
            compose.onNodeWithTag("toolbar-preview").captureToImage().asAndroidBitmap()
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun narrowPhoneKeepsCountHorizontalAndActionsWork() {
        show(320)
        assertCountIsComplete(); assertControlsInsideToolbar()
        val play = compose.onNodeWithTag("catalog-play-all").getUnclippedBoundsInRoot()
        val sort = compose.onNodeWithTag("catalog-sort").getUnclippedBoundsInRoot()
        assertTrue("Normal phone text stays in one row after folding direction into the menu",
            kotlin.math.abs((play.top.value + play.bottom.value - sort.top.value - sort.bottom.value) / 2) <= 1f)
        compose.onNodeWithTag("catalog-sort-order").assertDoesNotExist()
        capture("catalog-toolbar-phone.png")
        compose.onNodeWithTag("catalog-play-all").performClick(); assertEquals(1, played)
        compose.onNodeWithTag("catalog-sort").performClick()
        compose.onNodeWithText(uiString(R.string.recently_played)).performClick()
        compose.runOnIdle { assertEquals("last_played_at", state.value.sort) }
        compose.onNodeWithTag("catalog-sort").performClick()
        compose.onNodeWithTag("catalog-sort-order-desc").performClick()
        compose.runOnIdle { assertEquals("desc", state.value.order) }
        compose.onNodeWithTag("catalog-sort").performClick()
        compose.onNodeWithTag("catalog-sort-order-desc").performClick()
        compose.runOnIdle { assertEquals("Selecting the current direction must not toggle it", "desc", state.value.order) }
        compose.onNodeWithTag("catalog-more").assertDoesNotExist()
    }

    @Test fun indexedPhoneUsesOne48dpRowWith16dpLeadingInset() {
        state.value = state.value.copy(tab = "library")
        show(390 - 48)
        assertCountIsComplete("catalog-sort")
        assertControlsInsideToolbar(playInMenu = true)
        val preview = compose.onNodeWithTag("toolbar-preview").fetchSemanticsNode().boundsInRoot
        val toolbar = compose.onNodeWithTag("catalog-toolbar").fetchSemanticsNode().boundsInRoot
        val unit = preview.width / (390 - 48)
        assertEquals(48 * unit, preview.height, 1f)
        assertEquals(16 * unit, toolbar.left - preview.left, 1f)
    }

    @Test fun musicSortKeepsItsAnchorAcrossLabelsCountsAndLoading() {
        state.value = state.value.copy(tab = "library")
        show(320)
        val start = compose.onNodeWithTag("toolbar-preview").getUnclippedBoundsInRoot()
        fun checkPosition() {
            val sort = compose.onNodeWithTag("catalog-sort").getUnclippedBoundsInRoot()
            assertEquals(start.left.value + 16, sort.left.value, 1f)
            assertEquals(start.top.value, sort.top.value, 1f)
            assertCountIsComplete("catalog-sort")
            assertControlsInsideToolbar(playInMenu = true)
        }
        checkPosition()
        compose.onNodeWithTag("catalog-sort").performClick()
        compose.onNodeWithText(uiString(R.string.recently_played)).performClick()
        compose.runOnIdle { state.value = state.value.copy(total = 1672) }
        checkPosition()
        val sort = compose.onNodeWithTag("catalog-sort")
        val play = compose.onNodeWithTag("catalog-play-all")
        sort.performClick()
        play.performScrollTo().assertTextEquals(uiString(R.string.play_from_start)).performClick()
        assertEquals(1, played)
        checkPosition()
        val indicator = compose.onNodeWithContentDescription(uiString(R.string.preparing), useUnmergedTree = true)
        val count = compose.onNodeWithTag("catalog-count")
        val toolbar = compose.onNodeWithTag("catalog-toolbar")
        fun edges() = listOf(sort, count, toolbar).map { it.fetchSemanticsNode().boundsInRoot }
        val frames = mutableListOf(edges())
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { state.value = state.value.copy(collectionRequest = CollectionRequest.PlayAll) }
            repeat(26) {
                compose.mainClock.advanceTimeByFrame()
                frames += edges()
                if (it == 2) indicator.assertDoesNotExist()
            }
            indicator.assert(hasAnyAncestor(hasTestTag("catalog-sort"))).assertIsDisplayed()
        } finally { compose.mainClock.autoAdvance = true }
        val drift = MotionAssertions.staysPut("sort right", frames.map { it[0].right }, 0f) +
            MotionAssertions.staysPut("sort top", frames.map { it[0].top }, 0f) +
            MotionAssertions.staysPut("count left", frames.map { it[1].left }, 0f) +
            MotionAssertions.staysPut("toolbar bottom", frames.map { it[2].bottom }, 0f)
        assertTrue(drift.toString(), drift.isEmpty())
        checkPosition()
        sort.performClick()
        play.performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(total = 0, collectionRequest = null) }
        play.assertTextEquals(uiString(R.string.play_from_start)).assertIsNotEnabled()
    }

    @Test fun musicKeepsSortOnTopWithLargeCountsAndFonts() {
        state.value = state.value.copy(tab = "library", total = 12_345_678, sort = "last_played_at")
        show(320, 2f)
        val count = compose.onNodeWithTag("catalog-count").getUnclippedBoundsInRoot()
        val sort = compose.onNodeWithTag("catalog-sort").getUnclippedBoundsInRoot()
        assertTrue("Count follows sort without overlap", count.left >= sort.right || count.top >= sort.bottom)
        assertCountIsComplete(alignedWith = null)
        assertControlsInsideToolbar(playInMenu = true)
        capture("music-toolbar-large-font.png")
        compose.onNodeWithTag("catalog-sort").performClick()
        compose.onNodeWithTag("catalog-play-all").performScrollTo().assertIsDisplayed().performTouchInput { click() }
        assertEquals(1, played)
    }

    @Test fun veryNarrowViewportUsesSecondRowRatherThanClippingCount() {
        show(240)
        assertCountIsComplete(); assertControlsInsideToolbar()
        val play = compose.onNodeWithTag("catalog-play-all").getUnclippedBoundsInRoot()
        val sort = compose.onNodeWithTag("catalog-sort").getUnclippedBoundsInRoot()
        assertTrue(sort.top >= play.bottom)
    }

    @Test fun enlargedFontKeepsFourDigitCountAndAllActionsVisible() {
        state.value = state.value.copy(total = 1672, sort = "last_played_at")
        show(320, 2f)
        assertCountIsComplete(); assertControlsInsideToolbar()
        capture("catalog-toolbar-large-font.png")
    }

    @Test fun wideScreenKeepsSingleRow() {
        state.value = state.value.copy(total = 1672)
        show(700)
        assertCountIsComplete(); assertControlsInsideToolbar()
        val play = compose.onNodeWithTag("catalog-play-all").getUnclippedBoundsInRoot()
        val sort = compose.onNodeWithTag("catalog-sort").getUnclippedBoundsInRoot()
        assertTrue(kotlin.math.abs((play.top.value + play.bottom.value - sort.top.value - sort.bottom.value) / 2) <= 1f)
        capture("catalog-toolbar-wide.png")
    }

    @Test fun standardPhoneAlbumPreservesSingleRowAndSongSpace() {
        state.value = state.value.copy(collection = "albums", sort = "track_number")
        show(411)
        compose.onNodeWithTag("catalog-count").assertDoesNotExist()
        compose.onNodeWithTag("catalog-more").assertDoesNotExist()
        compose.onNodeWithTag("album-download").performClick()
        assertEquals(1, downloaded)
        assertEquals(0, played)
        assertControlsInsideToolbar()
        val play = compose.onNodeWithTag("catalog-play-all").getUnclippedBoundsInRoot()
        val sort = compose.onNodeWithTag("catalog-sort").getUnclippedBoundsInRoot()
        assertTrue(kotlin.math.abs((play.top.value + play.bottom.value - sort.top.value - sort.bottom.value) / 2) <= 1f)
    }

    @Test fun albumPlayKeepsActionsAndFirstTrackAnchoredWhilePreparing() {
        state.value = state.value.copy(collection = "albums", sort = "track_number")
        show(360)
        val play = compose.onNodeWithTag("catalog-play-all")
        val sort = compose.onNodeWithTag("catalog-sort")
        val download = compose.onNodeWithTag("album-download")
        val toolbar = compose.onNodeWithTag("catalog-toolbar")
        val frames = mutableListOf<List<Float>>()
        fun sample() {
            val button = play.fetchSemanticsNode().boundsInRoot
            val sortBounds = sort.fetchSemanticsNode().boundsInRoot
            frames += listOf(button.right, button.bottom, sortBounds.left, sortBounds.top,
                download.fetchSemanticsNode().boundsInRoot.top, toolbar.fetchSemanticsNode().boundsInRoot.bottom)
        }
        compose.mainClock.autoAdvance = false
        try {
            sample()
            play.performClick()
            val indicator = hasContentDescription(uiString(R.string.preparing))
            for (request in listOf(CollectionRequest.PlayAll, null, CollectionRequest.Download, null)) {
                compose.runOnIdle { state.value = state.value.copy(collectionRequest = request) }
                repeat(26) {
                    compose.mainClock.advanceTimeByFrame()
                    sample()
                    if (it == 2) compose.onNode(indicator, useUnmergedTree = true).assertDoesNotExist()
                }
                if (request != null) {
                    val target = if (request == CollectionRequest.PlayAll) "catalog-play-all" else "album-download"
                    compose.onNode(indicator, useUnmergedTree = true)
                        .assert(hasAnyAncestor(hasTestTag(target))).assertIsDisplayed()
                }
            }
        } finally { compose.mainClock.autoAdvance = true }
        val problems = listOf("play right", "play bottom", "sort left", "sort top", "download top", "toolbar bottom")
            .flatMapIndexed { i, label -> MotionAssertions.staysPut(label, frames.map { it[i] }, tolerancePx = 0f) }
        assertTrue(problems.toString(), problems.isEmpty())
    }

    @Test fun manualPlaylistKeepsCompactOriginalActions() {
        state.value = state.value.copy(collection = "playlists")
        show(320)
        assertCountIsComplete()
        compose.onNodeWithTag("catalog-sort").assertDoesNotExist()
        compose.onNodeWithTag("catalog-more").performClick()
        compose.onNodeWithText(uiString(R.string.multi_select_add)).assertIsDisplayed()
    }

    @Test fun emptyAndCollectingListsStillDisablePlayback() {
        state.value = state.value.copy(total = 0)
        show(320)
        assertCountIsComplete(); assertControlsInsideToolbar()
        compose.onNodeWithTag("catalog-play-all").assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(total = 28, collectionRequest = CollectionRequest.PlayAll) }
        compose.onNodeWithText(uiString(R.string.play_all)).assertIsDisplayed()
        compose.onNodeWithTag("catalog-play-all").assertIsNotEnabled()
        assertCountIsComplete(); assertControlsInsideToolbar()
    }
}
