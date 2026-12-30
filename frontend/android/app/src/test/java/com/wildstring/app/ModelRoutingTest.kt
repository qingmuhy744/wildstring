package com.wildstring.app

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.wildstring.app.data.jsonBody
import com.wildstring.app.ui.ModelRoutingDialog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class, qualifiers = "zh-rCN-w360dp-h720dp-port")
class ModelRoutingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun onlyManagedConnectionsCanChangeRouteAndReuseTheReturnedVersion() {
        val calls = mutableListOf<Triple<String, Long, Boolean>>()
        fun model(version: Long, direct: Boolean) = jsonBody(
            "id" to "primary", "name" to "海外模型", "model" to "demo", "version" to version,
            "direct_connection" to direct,
        )
        compose.setContent {
            MaterialTheme {
                ModelRoutingDialog(
                    load = { listOf(model(3, false), jsonBody("name" to "只读连接", "read_only" to true)) },
                    save = { id, version, direct ->
                        calls += Triple(id, version, direct)
                        model(version + 1, direct)
                    },
                    dismiss = {},
                )
            }
        }
        compose.onNodeWithText("只读连接").assertDoesNotExist()
        val row = compose.onNodeWithText("海外模型")
        row.assertIsDisplayed().assertIsOff().performClick()
        row.assertIsOn().performClick()
        row.assertIsOff()
        assertEquals(listOf(Triple("primary", 3L, true), Triple("primary", 4L, false)), calls)
    }
}
