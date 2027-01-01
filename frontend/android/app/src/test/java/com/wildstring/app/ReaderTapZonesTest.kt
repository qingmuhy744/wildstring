package com.wildstring.app

import android.app.Application
import com.wildstring.app.ui.AndroidLayoutMode
import com.wildstring.app.ui.ReaderTapSettings
import com.wildstring.app.ui.ReaderTapZones
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class ReaderTapZonesTest {
    @Test fun independentEdgesAndSwappingKeepTheCenterReachable() {
        val rightHand = ReaderTapZones().resize(true, 18, false).resize(false, 36, false)
        assertEquals(46, rightHand.center)
        assertEquals(ReaderTapZones(36, 18), rightHand.swapped())
        assertEquals(listOf(-1, 0, 0, 1), listOf(.17f, .18f, .64f, .65f).map(rightHand::turn))
        val rightMax = rightHand.resize(false, 68, false)
        assertEquals(ReaderTapZones(18, 45), rightMax)
        assertEquals(ReaderTapZones(35, 45), rightMax.resize(true, 45, false))
        assertEquals(ReaderTapZones(45, 35), rightMax.swapped().resize(false, 46, false))
        assertEquals(5, rightMax.resize(true, -10, false).left)
    }

    @Test fun linkedHandlesClampBothEdgesAtFortyPercent() {
        for (left in listOf(true, false)) {
            val zones = ReaderTapZones(14, 34)
            assertEquals(ReaderTapZones(5, 5), zones.resize(left, 1, true))
            assertEquals(ReaderTapZones(22, 22), zones.resize(left, 22, true))
            assertEquals(20, zones.resize(left, 45, true).center)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class ReaderTapSettingsTest {
    @Test fun phoneAndPadKeepSeparateLocalWidthsOnReopen() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("pdf-tools", 0)
        fun phone() = ReaderTapSettings(prefs, AndroidLayoutMode.Phone)
        fun pad() = ReaderTapSettings(prefs, AndroidLayoutMode.Pad)
        assertEquals(ReaderTapZones(), phone().zones)
        phone().save(ReaderTapZones(18, 36))
        assertEquals(ReaderTapZones(), pad().zones)
        pad().save(ReaderTapZones(34, 34))
        assertEquals(ReaderTapZones(18, 36), phone().zones)
        assertEquals(ReaderTapZones(34, 34), pad().zones)
    }
}
