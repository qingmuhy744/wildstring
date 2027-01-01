package com.wildstring.app

import com.wildstring.app.ui.designsystem.formatBytes
import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineSizeTest {
    @Test fun partialFilesNeverRoundDownToZero() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("1 B", formatBytes(1))
        assertEquals("1023 KB", formatBytes(1048575))
        assertEquals("1.0 MB", formatBytes(1048576))
    }

    @Test fun transferSizesShareOneUnitAcrossBoundaries() {
        assertEquals("0.5 / 21.8 MB", formatBytes(524288, 22_859_571))
        assertEquals("14.2 / 21.8 MB", formatBytes(14_889_779, 22_859_571))
        assertEquals("1.5 GB", formatBytes(1_610_612_736))
    }
}
