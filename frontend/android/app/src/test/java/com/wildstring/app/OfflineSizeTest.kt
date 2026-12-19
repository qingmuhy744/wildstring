package com.wildstring.app

import com.wildstring.app.ui.offlineSize
import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineSizeTest {
    @Test fun partialFilesNeverRoundDownToZero() {
        assertEquals("0 MiB", offlineSize(0))
        assertEquals("1 B", offlineSize(1))
        assertEquals("1023 KiB", offlineSize(1048575))
        assertEquals("1 MiB", offlineSize(1048576))
    }
}
