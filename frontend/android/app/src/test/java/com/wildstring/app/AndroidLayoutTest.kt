package com.wildstring.app

import androidx.compose.ui.unit.dp
import com.wildstring.app.ui.ALPHABET_RAIL_WIDTH
import com.wildstring.app.ui.ALPHABET_RAIL_GAP
import com.wildstring.app.ui.CATALOG_TOOLBAR_HEIGHT
import com.wildstring.app.ui.alphabetGutter
import com.wildstring.app.ui.alphabetLift
import com.wildstring.app.ui.AndroidLayoutMode
import com.wildstring.app.ui.androidLayoutMode
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidLayoutTest {
    @Test fun railUsesTrailingWhitespaceWithoutTakingSpaceFromCardsOrSortControls() {
        assertEquals(28.dp, ALPHABET_RAIL_WIDTH)
        assertEquals(4.dp, ALPHABET_RAIL_GAP)
        assertEquals(48.dp, CATALOG_TOOLBAR_HEIGHT)
        assertEquals(48.dp, alphabetGutter(true))
        assertEquals(0.dp, alphabetGutter(false))
    }

    @Test fun railLiftFallsAwaySymmetricallyFromTheFinger() {
        assertEquals(1f, alphabetLift(0), .001f)
        assertEquals(.801f, alphabetLift(1), .001f)
        assertEquals(alphabetLift(2), alphabetLift(-2), .001f)
        assertEquals(0f, alphabetLift(6), .001f)
    }

    @Test fun rotatingAPhoneOrUsingANarrowSplitWindowKeepsPhoneNavigation() {
        for ((width, height) in listOf(390 to 844, 844 to 390, 599 to 1000, 1000 to 599)) {
            assertEquals(AndroidLayoutMode.Phone, androidLayoutMode(width, height))
        }
    }
    @Test fun unfoldedAndTabletWindowsUsePadInBothOrientations() {
        for ((width, height) in listOf(600 to 900, 900 to 600, 800 to 1200, 1200 to 800)) {
            assertEquals(AndroidLayoutMode.Pad, androidLayoutMode(width, height))
        }
    }
}
