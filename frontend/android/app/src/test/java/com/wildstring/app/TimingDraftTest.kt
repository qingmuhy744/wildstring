package com.wildstring.app

import com.wildstring.app.ui.TimingDraft
import org.junit.Assert.*
import org.junit.Test

class TimingDraftTest {
    @Test fun correctionPreservesAdjacentTimestampsAndUndoRestoresTheExactOriginal() {
        val draft = TimingDraft("[00:01.02]first\n[00:02.300]second\n[00:03.4]third")
        assertEquals(listOf(1020L, 2300L, 3400L), draft.times.toList())
        draft.cursor = 1
        draft.mark(3600)
        assertTrue(draft.outOfOrder)
        assertFalse(draft.canUndo)
        draft.mark(2150)
        assertEquals(2, draft.cursor)
        assertEquals("[00:02.150]second", draft.generate().lines()[1])
        draft.cursor = 0
        draft.undo()
        assertFalse(draft.dirty)
        assertEquals(1, draft.cursor)
    }
}
