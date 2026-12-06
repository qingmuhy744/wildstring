package com.wildstring.app

import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.nextSnackbarMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SnackbarMessageTest {
    @Test fun actionFeedbackTakesPriorityOverQueueSync() {
        assertEquals("已加入播放队列", nextSnackbarMessage(MusicState(mutationMessage = "已加入播放队列"), syncError = "同步失败"))
    }

    @Test fun syncErrorIsUsedWithoutAnAction() {
        assertEquals("同步失败", nextSnackbarMessage(MusicState(), syncError = "同步失败"))
        assertNull(nextSnackbarMessage(MusicState(), syncError = null))
    }

    @Test fun favoriteFailureReachesPlayerFeedbackWithoutRepeatingCatalogError() {
        val loadingFailed = MusicState(error = "曲库加载失败")
        assertNull(nextSnackbarMessage(loadingFailed, syncError = null))
        val favoriteFailed = loadingFailed.copy(mutationMessage = "收藏未保存")
        assertEquals("收藏未保存", nextSnackbarMessage(favoriteFailed, syncError = null))
        assertEquals("曲库加载失败", favoriteFailed.error)
    }
}
