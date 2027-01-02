package com.wildstring.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.SuccessResult
import com.wildstring.app.ui.BookCoverThumb
import com.wildstring.app.ui.LocalDarkAppearance
import com.wildstring.app.ui.LyricsStage
import com.wildstring.app.ui.designsystem.BookCoverCard
import com.wildstring.app.ui.designsystem.DetailHeroShell
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37], application = Application::class, qualifiers = "zh-rCN-w432dp-h768dp-port-mdpi",
    instrumentedPackages = ["com.wildstring.app.data.SessionStore", "com.wildstring.app.playback.AudioCache"],
    shadows = [BookPlaybackSyncConflictTest.MemorySessionKey::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtworkRenderingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun squareBookKeepsBothEdgesAndProgressAndReusesItsPixelsForTheGlow() {
        val library = ScreenLibrary()
        val book = library.books[1].copy(id = "B", hasCover = true)
        val loads = AtomicInteger()
        val vm = compose.runOnUiThread {
            val context = compose.activity.application
            val image = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            canvas.drawColor(Color.Blue.toArgb())
            val marker = Paint().apply { color = Color.Red.toArgb() }
            canvas.drawRect(0f, 0f, 9f, 100f, marker)
            canvas.drawRect(91f, 0f, 100f, 100f, marker)
            val loader = ImageLoader.Builder(context).networkObserverEnabled(false).diskCache(null).components {
                add(Interceptor { chain ->
                    loads.incrementAndGet()
                    if (chain.request.data.toString().endsWith("rev=1")) ErrorResult(null, chain.request, IOException())
                    else SuccessResult(BitmapDrawable(context.resources, image), chain.request, DataSource.MEMORY_CACHE)
                })
            }.build()
            library.createViewModel(compose.activity, loader)
        }
        var revision by mutableIntStateOf(0)
        var dark by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalDarkAppearance provides dark) {
                Box(Modifier.size(300.dp, 150.dp).background(Color.Black).testTag("hero")) {
                    DetailHeroShell(artworkId = book.id) { sample ->
                        BookCoverCard(.42f, Modifier.align(androidx.compose.ui.Alignment.End).width(100.dp).testTag("book")) {
                            BookCoverThumb(vm, book, Modifier.fillMaxSize(), shape = null, cacheRevision = revision, onArtwork = sample)
                        }
                    }
                }
            }
        }
        val cover = compose.onNodeWithTag("book")
        fun pixels() = cover.captureToImage().toPixelMap()
        fun glow() = compose.onNodeWithTag("hero").captureToImage().toPixelMap()[42, 2]
        compose.waitUntil(10_000) { glow().blue > .04f && pixels()[50, 12].blue > .5f }
        val tint = glow()
        assertTrue(tint.blue > tint.red && tint.red > 0f)
        val full = pixels()
        assertEquals(100, full.width)
        assertEquals(150, full.height)
        assertEquals(Color.Red, full[12, 75])
        assertEquals(Color.Red, full[87, 75])
        assertEquals(Color.Blue, full[50, 75])
        assertNotEquals(full[39, 146], full[44, 146])
        assertEquals(1, loads.get())

        // A failed refresh must drop the old glow, restore C3 and follow theme changes without a retry.
        compose.runOnIdle { revision++ }
        compose.waitForIdle()
        assertEquals(2, loads.get())
        assertTrue("missing fallback: ${glow()}", glow().red > glow().blue)
        val night = pixels()
        assertTrue(night[12, 75].red > night[12, 75].blue)
        compose.runOnIdle { dark = false }
        val day = pixels()
        assertTrue(day[12, 75].blue > night[12, 75].blue)
        assertEquals(full[39, 146], day[39, 146])
        assertEquals(2, loads.get())
    }

    @Test fun lyricsStageKeepsSquareCoverInRectangularPortraitAndLandscapeStages() {
        var motion by mutableStateOf(true)
        var lyrics by mutableStateOf(false)
        var portrait by mutableStateOf(true)
        compose.setContent {
            val width = if (portrait) 260.dp else 380.dp
            val height = if (portrait) 380.dp else 260.dp
            Box(Modifier.size(width, height).testTag("stage"), contentAlignment = Alignment.Center) {
                LyricsStage(lyrics, motion) { showingLyrics ->
                    if (showingLyrics) Box(Modifier.fillMaxSize().testTag("lyrics"))
                    else Box(Modifier.size(260.dp).testTag("cover"))
                }
            }
        }
        for (isPortrait in listOf(true, false)) {
            for (isMotion in listOf(true, false)) {
                compose.runOnIdle {
                    portrait = isPortrait
                    motion = isMotion
                    lyrics = false
                }
                compose.waitForIdle()
                val stage = compose.onNodeWithTag("stage").fetchSemanticsNode().boundsInRoot
                val cover = compose.onNodeWithTag("cover").fetchSemanticsNode().boundsInRoot
                assertEquals("portrait=$isPortrait motion=$isMotion width", 260f, cover.width, 1f)
                assertEquals("portrait=$isPortrait motion=$isMotion height", 260f, cover.height, 1f)
                assertEquals("portrait=$isPortrait motion=$isMotion centerX", stage.center.x, cover.center.x, 1f)
                assertEquals("portrait=$isPortrait motion=$isMotion centerY", stage.center.y, cover.center.y, 1f)

                compose.runOnIdle { lyrics = true }
                compose.waitForIdle()
                val lyricsBounds = compose.onNodeWithTag("lyrics").fetchSemanticsNode().boundsInRoot
                assertEquals("portrait=$isPortrait motion=$isMotion lyrics width", stage.width, lyricsBounds.width, 1f)
                assertEquals("portrait=$isPortrait motion=$isMotion lyrics height", stage.height, lyricsBounds.height, 1f)
            }
        }
    }
}
