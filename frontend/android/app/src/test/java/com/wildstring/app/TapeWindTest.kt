package com.wildstring.app

import com.wildstring.app.ui.tapeWindDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class TapeWindTest {
    @Test fun onlySeeksWindInTheDirectionOfTheJump() {
        assertEquals(0, tapeWindDirection(10_000, 10_250))
        assertEquals(0, tapeWindDirection(10_000, 12_000))
        assertEquals(0, tapeWindDirection(10_000, 10_000))
        assertEquals(1, tapeWindDirection(10_000, 60_000))
        assertEquals(-1, tapeWindDirection(60_000, 10_000))
    }
}
