package com.wildstring.app

import com.wildstring.app.ui.nextSnackbarMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SnackbarMessageTest {
    @Test fun actionFeedbackTakesPriorityOverQueueSync() {
        assertEquals("已加入播放队列", nextSnackbarMessage(mutationMessage = "已加入播放队列", syncError = "同步失败"))
    }

    @Test fun syncErrorIsUsedWithoutAnAction() {
        assertEquals("同步失败", nextSnackbarMessage(mutationMessage = null, syncError = "同步失败"))
        assertNull(nextSnackbarMessage(mutationMessage = null, syncError = null))
    }
}
