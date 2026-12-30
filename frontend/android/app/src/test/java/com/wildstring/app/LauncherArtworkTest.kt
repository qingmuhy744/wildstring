package com.wildstring.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LauncherArtworkTest {
    @Test fun launcherKeepsItsFullSilhouetteUnderEveryMask() {
        val app = RuntimeEnvironment.getApplication()
        val launcher = app.getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable
        val size = 108 * 4
        fun raster(layer: Drawable): Bitmap {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            layer.setBounds(0, 0, size, size)
            layer.draw(Canvas(bitmap))
            return bitmap
        }
        val backing = raster(launcher.background)
        val mark = raster(launcher.foreground)
        val mono = raster(requireNotNull(launcher.monochrome))
        assertTrue(Color.green(backing.getPixel(0, 0)) > Color.green(backing.getPixel(size - 1, size - 1)))
        assertEquals(255, Color.alpha(mark.getPixel(size / 2, size / 2)))
        val radius = 33 * 4
        for (y in 0 until size) for (x in 0 until size) {
            val alpha = Color.alpha(mark.getPixel(x, y))
            assertEquals(255, Color.alpha(backing.getPixel(x, y)))
            assertEquals(alpha, Color.alpha(mono.getPixel(x, y)))
            val dx = x + .5f - size / 2
            val dy = y + .5f - size / 2
            if (dx * dx + dy * dy > radius * radius) assertEquals(0, alpha)
        }
        val inline = raster(requireNotNull(app.getDrawable(R.drawable.ic_wildstring)))
        assertEquals(0, Color.alpha(inline.getPixel(0, 0)))
        assertEquals(mark.getPixel(size / 2, size / 2), inline.getPixel(size / 2, size / 2))
    }
}
