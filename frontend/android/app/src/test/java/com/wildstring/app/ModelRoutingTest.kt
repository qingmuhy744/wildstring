package com.wildstring.app

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.wildstring.app.data.jsonBody
import com.wildstring.app.ui.ModelRoutingDialog
import com.wildstring.app.ui.ModelRoleDialog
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

    @Test fun sceneDefaultsCanBeClearedAndSavedTogetherAtTheLoadedVersion() {
        val initial = jsonBody("version" to 3, "chat" to "one", "deep" to null, "vision" to null)
        val models = listOf(
            jsonBody("id" to "one", "name" to "日常", "model" to "light", "enabled" to true),
            jsonBody("id" to "two", "name" to "推理", "model" to "pro", "enabled" to true),
            jsonBody("id" to "off", "enabled" to false),
        )
        var saved: com.google.gson.JsonObject? = null
        compose.setContent {
            MaterialTheme {
                ModelRoleDialog(load = { initial to models }, save = { saved = it }, dismiss = {})
            }
        }
        fun select(role: String) = compose.onNode(hasTestTag("ai-connection-choice") and
            hasAnyAncestor(hasTestTag("model-role-$role"))).performScrollTo().performClick()
        select("chat")
        compose.onNodeWithTag("ai-connection-off").assertDoesNotExist()
        compose.onNodeWithTag("ai-connection-auto").performClick()
        select("deep")
        compose.onNodeWithTag("ai-connection-two").performClick()
        select("vision")
        compose.onNodeWithTag("ai-connection-one").performClick()
        compose.onNodeWithTag("model-roles-save").performClick()
        compose.waitForIdle()
        assertEquals(jsonBody("version" to 3, "chat" to null, "deep" to "two", "vision" to "one"), saved)
    }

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
