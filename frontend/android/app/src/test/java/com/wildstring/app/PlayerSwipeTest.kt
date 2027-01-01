package com.wildstring.app

import com.wildstring.app.ui.committedPlayerSwipe
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSwipeTest {
    @Test fun distanceOrAFlingInTheSameDirectionCommits() {
        for (threshold in listOf(52f, 72f)) {
            assertTrue(committedPlayerSwipe(threshold, 0f, threshold))
            assertFalse(committedPlayerSwipe(threshold - 1, 0f, threshold))
            assertTrue(committedPlayerSwipe(16f, 1100f, threshold))
            assertFalse(committedPlayerSwipe(15f, 2200f, threshold))
            assertFalse(committedPlayerSwipe(16f, 1099f, threshold))
            assertFalse(committedPlayerSwipe(32f, -1300f, threshold))
            assertFalse(committedPlayerSwipe(-threshold, -1300f, threshold))
        }
    }
}
