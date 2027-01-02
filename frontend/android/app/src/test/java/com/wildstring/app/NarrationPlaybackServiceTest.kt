package com.wildstring.app

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.pm.ServiceInfo
import androidx.media3.common.Player
import androidx.test.platform.app.InstrumentationRegistry
import com.wildstring.app.playback.NARRATION_NOTIFICATION_ID
import com.wildstring.app.playback.NarrationPlaybackService
import com.wildstring.app.playback.narrationCommands
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class NarrationPlaybackServiceTest {
    @Test fun privatePlaybackServiceHasIndependentNotificationAndParagraphOnlyTransport() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val component = ComponentName(context, NarrationPlaybackService::class.java)
        val info = context.packageManager.getServiceInfo(component, 0)
        assertFalse(info.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, info.foregroundServiceType)
        assertEquals(1003, NARRATION_NOTIFICATION_ID)
        for (command in listOf(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_NEXT)) {
            assertTrue(narrationCommands.contains(command))
        }
        for (command in listOf(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SET_MEDIA_ITEM)) {
            assertFalse(narrationCommands.contains(command))
        }
    }

    @Test fun ordinaryTrimSkipsActivePlaybackButCriticalPressureAlwaysReleases() {
        for (active in listOf(true, false)) {
            val released = mutableListOf<Boolean>()
            trimReaderModels(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, active, released::add)
            trimReaderModels(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, active, released::add)
            trimReaderModels(ComponentCallbacks2.TRIM_MEMORY_MODERATE, active, released::add)
            assertEquals(if (active) emptyList() else listOf(false, false), released)
            released.clear()
            trimReaderModels(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, active, released::add)
            trimReaderModels(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, active, released::add)
            assertEquals(listOf(true, true), released)
        }
    }
}
