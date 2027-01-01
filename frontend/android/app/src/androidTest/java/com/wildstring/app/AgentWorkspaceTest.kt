package com.wildstring.app

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wildstring.app.data.*
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.ui.WildStringApp
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AgentWorkspaceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private class Fixture : AutoCloseable {
        val server = MockWebServer(); val requests = ConcurrentLinkedQueue<Pair<String, JsonObject>>()
        val writes = AtomicInteger(); var status = "pending"; var version = 1; var read = false
        @Volatile var aiEnabled = true
        @Volatile var remaining = 7
        @Volatile var connections = """[{"id":"test","name":"测试","model":"test","enabled":true}]"""
        @Volatile var tasks = "[]"
        @Volatile var schedulesGate: CountDownLatch? = null
        @Volatile var readAllGate: CountDownLatch? = null
        @Volatile var inboxRefreshGate: CountDownLatch? = null
        @Volatile var rejectReadAll = false
        @Volatile var draftActionResponseDelayMs = 0L
        @Volatile var history = "[]"
        @Volatile var rejectHistoryDelete = false
        @Volatile var rejectMessage = false
        @Volatile var archiveHits: String? = null
        @Volatile var deliveries = "[]"
        val targets = linkedMapOf<String, JsonObject>()
        @Volatile var rejectChannelTest = false
        private var preferences = JsonParser.parseString("""
            {"outbound_enabled":false,"telegram_enabled":true,"event_types":["draft.pending"],"min_severity":"info",
             "quiet_start":null,"quiet_end":null,"timezone":"Asia/Shanghai"}
        """).asJsonObject
        @Volatile var memoryContent = ""
        var memoryVersion = 1
        @Volatile var searchEnabled = false
        var replacementDraft: JsonObject? = null
        var noticeEventType = "draft.pending"; var noticeTitle = "新草案待确认"; var noticeSummary = "已生成 1 份草案，尚未应用。"
        var noticeDraftStatus: String? = null; var noticeDraftRevertible = false
        val trace = "b".repeat(32)
        fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setHeader("X-Wildstring-Trace-Id", trace).setBody(body)
        fun draft(): String {
            replacementDraft?.let { value ->
                value.addProperty("status", status)
                value.addProperty("version", version)
                value.addProperty("revertible", status == "applied" && noticeDraftRevertible)
                if (status == "reverted") value.addProperty("reverted_at", "2026-12-11T15:00:00Z")
                return value.toString()
            }
            return """{"id":"draft-one","kind":"playlist","title":"久未听的收藏","payload":{"name":"重新听见","track_ids":["song-a","song-b"]},"before":{"name":"原歌单"},"evidence":[{"source":"library","summary":"从本人收藏挑选"}],"status":"$status","version":$version,"revertible":${status == "applied" && noticeDraftRevertible},"created_at":"2026-10-17T12:00:00Z","trace_id":"$trace"}"""
        }
        init {
            server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this@Fixture) {
                val path = request.requestUrl!!.encodedPath
                val body = request.body.readUtf8().takeIf { it.isNotBlank() }?.let { JsonParser.parseString(it).asJsonObject } ?: JsonObject()
                requests += (request.method + " " + path) to body
                if (request.method != "GET" && path.contains("/agent/")) writes.incrementAndGet()
                if (path.endsWith("/auth/status")) return@synchronized json("""{"configured":true,"authenticated":${request.getHeader("Cookie") != null},"user":{"id":"agent-alice","username":"alice","profile":"owner"}}""")
                if (path.endsWith("/auth/login")) return@synchronized json("{}").setHeader("Set-Cookie", "wildstring_session=agent-alice; Path=/; Max-Age=3600")
                if (path == "/api/v1/ai/catalog-gaps") {
                    if (requests.count { it.first.endsWith("/catalog-gaps") } == 1) return@synchronized json("{}").setResponseCode(503)
                    return@synchronized json("""{"artist":"许嵩","total_target":0,"matched":[],"missing":[]}""")
                }
                if (path == "/api/v1/agent/access") {
                    if (request.method == "PUT") {
                        assertEquals(setOf("search_enabled"), body.keySet())
                        searchEnabled = body.flag("search_enabled")
                    }
                    return@synchronized json("""{"enabled":$aiEnabled,"daily_limit":10,"timezone":"Asia/Shanghai","used_today":${10-remaining},"remaining":$remaining,"background_allowed":false,"search_available":$aiEnabled,"search_enabled":$searchEnabled}""")
                }
                if (path == "/api/v1/agent/notification-preferences") {
                    if (request.method == "PUT") preferences = body
                    return@synchronized json(preferences.toString())
                }
                if (path == "/api/v1/agent/deliveries") return@synchronized json("""{"items":$deliveries}""")
                if (path == "/api/v1/agent/deliveries/d1/retry") {
                    deliveries = "[]"
                    return@synchronized json("{}")
                }
                if (path == "/api/v1/agent/notification-targets") {
                    if (request.method == "POST") {
                        val kind = body.text("kind")
                        targets[kind] = jsonBody("id" to kind, "kind" to kind, "name" to body.text("name"),
                            "verified" to (kind != "telegram"), "enabled" to body.flag("enabled"), "version" to 4,
                            "secret" to "hidden-server-secret", "webhook_url" to "https://hidden.example.test")
                        return@synchronized json(targets.getValue(kind).toString())
                    }
                    return@synchronized json("""{"items":${targets.values},"total":${targets.size}}""")
                }
                if (path.startsWith("/api/v1/agent/notification-targets/")) {
                    val id = path.substringAfter("/notification-targets/").substringBefore('/')
                    val target = targets.getValue(id)
                    when {
                        path.endsWith("/test") && rejectChannelTest ->
                            return@synchronized json("""{"detail":{"code":"webhook_rejected"}}""").setResponseCode(422)
                        path.endsWith("/verify") -> {
                            target.addProperty("verified", true)
                            target.addProperty("enabled", true)
                        }
                        request.method == "DELETE" -> targets.remove(id)
                        request.method == "PATCH" -> target.addProperty("enabled", body.flag("enabled"))
                    }
                    return@synchronized json("{}")
                }
                if (path == "/api/v1/agent/assistant-preferences") return@synchronized json("""{"retention_days":30,"context_summary":true,"long_term_memory":true}""")
                if (path == "/api/v1/agent/memories" || path == "/api/v1/agent/memories/memory-one") {
                    if (request.method == "POST" || request.method == "PATCH") { memoryContent = body.text("content"); memoryVersion++ }
                    if (request.method == "DELETE") memoryContent = ""
                    val memory = jsonBody("id" to "memory-one", "content" to memoryContent, "version" to memoryVersion)
                    return@synchronized if (request.method == "GET") json("""{"items":${if (memoryContent.isEmpty()) "[]" else "[$memory]"},"total":${if (memoryContent.isEmpty()) 0 else 1},"limit":100,"offset":0}""") else json(memory.toString())
                }
                if (path == "/api/v1/agent/notifications/read-all") {
                    readAllGate?.let { check(it.await(20, TimeUnit.SECONDS)) { "Read-all gate was not released" } }
                    if (rejectReadAll) return@synchronized json("{}").setResponseCode(500)
                    read = true; return@synchronized json("{}")
                }
                if (path == "/api/v1/agent/notifications" && read) inboxRefreshGate?.let { check(it.await(20, TimeUnit.SECONDS)) { "Inbox refresh gate was not released" } }
                if (path == "/api/v1/agent/notifications/read") { read = true; return@synchronized json("{}") }
                if (path == "/api/v1/agent/notifications") {
                    val noticeDraftStatusJson = noticeDraftStatus?.let { "\"$it\"" } ?: "null"
                    val noticeVersionJson = if (noticeDraftStatus != null) version.toString() else "null"
                    return@synchronized json("""{"items":[{"id":"notice-one","event_id":"event-one","event_type":"$noticeEventType","title":"$noticeTitle","summary":"$noticeSummary","severity":"info","draft_id":"draft-one","draft_status":$noticeDraftStatusJson,"draft_version":$noticeVersionJson,"draft_revertible":$noticeDraftRevertible,"trace_id":"$trace","created_at":"2026-10-17T12:00:00Z","read_at":${if (read) "\"2026-10-17T12:01:00Z\"" else "null"},"version":${if (read) 2 else 1}}],"total":1,"limit":100,"offset":0,"unread_count":${if (read) 0 else 1},"high_watermark":${if (read) 2 else 1},"next_cursor":"c${if (read) 2 else 1}"}""")
                }
                if (path == "/api/v1/agent/connections/test" && request.method == "PATCH") {
                    val connection = JsonParser.parseString(connections).asJsonArray.first().asJsonObject
                    connection.addProperty("direct_connection", body.flag("direct_connection"))
                    connection.addProperty("version", body.number("version") + 1)
                    connections = "[$connection]"
                    return@synchronized json(connection.toString())
                }
                if (path == "/api/v1/agent/connections") return@synchronized json("""{"items":$connections,"total":${JsonParser.parseString(connections).asJsonArray.size()},"limit":100,"offset":0}""").setBodyDelay(350, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (path == "/api/v1/agent/conversations" && request.method == "GET") return@synchronized json("""{"items":$history,"total":${JsonParser.parseString(history).asJsonArray.size()},"limit":100,"offset":0}""")
                if (path.startsWith("/api/v1/agent/conversations/history-")) {
                    val items = JsonParser.parseString(history).asJsonArray.map { it.asJsonObject }
                    val id = path.substringAfterLast('/')
                    val item = items.firstOrNull { it.text("id") == id } ?: return@synchronized json("{}").setResponseCode(404)
                    if (request.method == "PATCH") { item.addProperty("title", body.text("title")); history = items.joinToString(prefix = "[", postfix = "]") }
                    if (request.method == "DELETE") {
                        if (rejectHistoryDelete) { rejectHistoryDelete = false; return@synchronized json("""{"detail":"conversation_busy"}""").setResponseCode(409) }
                        history = items.filterNot { it.text("id") == id }.joinToString(prefix = "[", postfix = "]")
                        return@synchronized json("{\"ok\":true}")
                    }
                    return@synchronized json(item.toString())
                }
                if (path == "/api/v1/agent/conversations" && request.method == "POST") return@synchronized json("""{"id":"conversation-one","title":"新对话","messages":[],"runs":[]}""")
                if (rejectMessage && (path.endsWith("/conversation-one/messages") || path.endsWith("/conversation-one"))) {
                    return@synchronized json("{}").setResponseCode(503)
                }
                if (path.endsWith("/conversation-one/messages") && archiveHits != null) {
                    return@synchronized json("""{"id":"conversation-one","messages":[{"id":"reply","role":"assistant","content":"匹配到以下内容。","archive_hits":$archiveHits}],"runs":[]}""")
                }
                if (path.endsWith("/conversation-one/messages")) return@synchronized json("""{"id":"conversation-one","messages":[{"id":"message-user","role":"user","content":${body.get("content")}},{"id":"message-ai","role":"assistant","content":"已整理为草案，请查看后确认。"}],"runs":[{"id":"run-one","status":"succeeded","draft_ids":["draft-one"],"trace_id":"$trace"}]}""")
                if (path == "/api/v1/agent/drafts") return@synchronized json("""{"items":[${draft()}],"total":1,"limit":100,"offset":0}""")
                if (path.endsWith("/draft-one/approve") || path.endsWith("/draft-one/apply")) {
                    status = if (path.endsWith("/approve")) "approved" else "applied"
                    version++
                    return@synchronized json(draft())
                }
                if (path.endsWith("/draft-one/accept")) { assertEquals(version.toLong(), body.number("version")); assertTrue(body.text("idempotency_key").isNotBlank()); status = "applied"; return@synchronized json(draft()).setBodyDelay(draftActionResponseDelayMs, TimeUnit.MILLISECONDS) }
                if (path.endsWith("/draft-one/revert")) { assertEquals(version.toLong(), body.number("version")); status = "reverted"; version++; read = true; noticeDraftStatus = "reverted"; noticeDraftRevertible = false; return@synchronized json(draft()) }
                if (path.endsWith("/draft-one")) return@synchronized json(draft())
                if (path.endsWith("/stream")) {
                    val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("playback.mp3").use { it.readBytes() }
                    return@synchronized MockResponse().setHeader("Content-Type", "audio/mpeg").setBody(okio.Buffer().write(audio))
                }
                if (path.endsWith("/tracks/denied")) return@synchronized json("{}").setResponseCode(403)
                if (path.endsWith("/song-a") || path.endsWith("/song-b")) return@synchronized json("""{"id":"${path.substringAfterLast('/')}","title":"${if (path.endsWith("song-a")) "合成歌曲甲" else "合成歌曲乙"}","artists":["合成艺人"],"duration_ms":12000,"format":"mp3"}""")
                if (path == "/api/v1/agent/tasks" && request.method == "POST") return@synchronized json("""{"id":"task-one","status":"queued"}""")
                if (path == "/api/v1/agent/tasks") return@synchronized json("""{"items":$tasks,"total":${JsonParser.parseString(tasks).asJsonArray.size()},"limit":100,"offset":0}""")
                if (path == "/api/v1/agent/tasks/limited-task") return@synchronized json(JsonParser.parseString(tasks).asJsonArray[0].toString())
                if (path == "/api/v1/agent/schedules" && request.method == "GET") {
                    schedulesGate?.let { check(it.await(20, TimeUnit.SECONDS)) { "Schedules gate was not released" } }
                    return@synchronized json("""{"items":[],"total":0,"limit":100,"offset":0}""")
                }
                if (path.startsWith("/api/v1/agent/")) return@synchronized json("""{"items":[],"total":0,"limit":100,"offset":0}""")
                if (path.endsWith("/albums") || path.endsWith("/tracks")) return@synchronized json("""{"items":[],"total":0,"limit":50,"offset":0}""")
                json("{}").setResponseCode(404)
            } }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        }
        override fun close() = server.close()
    }
    private fun vm(): MusicViewModel = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
    private fun connect(vm: MusicViewModel, fixture: Fixture) {
        val address = fixture.server.url("/").newBuilder().host("127.0.0.1").build().toString()
        val login = compose.runOnIdle { vm.connect(address, "alice", "synthetic-password", true) }
        compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && !vm.state.value.connecting }
        if (fixture.aiEnabled && JsonParser.parseString(fixture.connections).asJsonArray.any { it.asJsonObject.flag("enabled") }) {
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("nav-assistant").fetchSemanticsNodes().isNotEmpty() }
        }
    }
    private fun openPreferences() {
        compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
        compose.onNodeWithTag("setting-category-assistant").performScrollTo().performClick()
    }
    private fun openNotifications() {
        openPreferences()
        compose.onNodeWithTag("setting-inbox").performScrollTo().performClick()
    }
    private fun closeNotifications() {
        compose.onNode(hasContentDescription(uiString(R.string.back)) and hasAnyAncestor(hasTestTag("feature-notifications"))).performClick()
        val settingsBack = compose.onNodeWithTag("settings-back")
        settingsBack.performClick()
        if (settingsBack.isDisplayed()) settingsBack.performClick()
        compose.onNodeWithContentDescription(uiString(R.string.settings_title)).assertIsDisplayed()
    }
    @Test fun disabledAiHidesAssistantAndSearchButKeepsMemory() {
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.aiEnabled = false
            connect(vm, fixture)
            openPreferences()
            compose.onNodeWithTag("setting-models").assertDoesNotExist()
            compose.onNodeWithTag("nav-assistant").assertDoesNotExist()
            compose.onNodeWithTag("agent-chat-input").assertDoesNotExist()
            compose.onNodeWithTag("agent-tab-connections").assertDoesNotExist()
            compose.onNodeWithText("整理方式", substring = false).assertDoesNotExist()
            assertFalse(fixture.requests.any { it.first.contains("/application-policy") })
            compose.onNodeWithText(uiString(R.string.settings_research)).performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.ai_access_denied)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("ai-search-enabled").assertDoesNotExist()
            compose.onNodeWithTag("agent-memory-input").performScrollTo().assertIsDisplayed()
            assertFalse(fixture.requests.any { it.first.endsWith("/search-settings") })
            capture("ai-disabled-phone.png")
        } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
    }
    @Test fun dailyAiLimitPreservesChatButDisablesSending() {
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.remaining = 0
            connect(vm, fixture)
            compose.onNodeWithTag("nav-assistant").performClick()
            capture("ai-exhausted-phone.png")
            compose.onNodeWithTag("agent-chat-input").performTextInput("测试额度")
            compose.onNodeWithText(uiString(R.string.ai_limit_reached)).assertIsDisplayed()
            compose.onNodeWithTag("agent-chat-send").assertIsNotEnabled()
        } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
    }
    @Test fun ownerCanChangeRouteOfDisabledModelWithoutSharingOrSendingCredentials() {
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.connections = """[{"id":"test","name":"本地模型","model":"example","version":3,"enabled":false,"direct_connection":false}]"""
            connect(vm, fixture)
            compose.runOnIdle { vm.settings.appearance("light") }
            compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
            compose.onNodeWithTag("setting-category-account").performScrollTo().performClick()
            compose.onNodeWithTag("setting-model-roles").assertExists()
            compose.onNodeWithTag("setting-model-routing").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("本地模型").fetchSemanticsNodes().isNotEmpty() }
            val toggle = compose.onNodeWithText("本地模型")
            toggle.assertIsOff()
            capture("model-route-light-phone.png")
            toggle.performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("本地模型") and isOn()).fetchSemanticsNodes().isNotEmpty() }
            val sent = fixture.requests.single { it.first == "PATCH /api/v1/agent/connections/test" }.second
            assertEquals(jsonBody("version" to 3, "direct_connection" to true), sent)
            compose.runOnIdle { vm.settings.appearance("dark") }
            capture("model-route-dark-phone.png", dark = true)
        } finally { compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() } } }
    }
    @Test fun researchSettingsAndExplicitMemoryCanBeSavedEditedAndDeleted() {
        val vm = vm()
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            openPreferences()
            compose.onNodeWithText(uiString(R.string.settings_research)).performScrollTo().performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("agent-memory-input").fetchSemanticsNodes().isNotEmpty() }
            // The switch is visible but disabled while preferences and memories load.
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("ai-search-enabled") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(uiString(R.string.ai_usage_reset, "Asia/Shanghai")).assertExists()
            compose.onNodeWithTag("ai-search-enabled").performScrollTo().assertIsOff().performClick()
            compose.waitUntil(10_000) { fixture.searchEnabled }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("ai-search-enabled") and isOn()).fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { vm.settings.appearance("light") }
            capture("ai-usage-light-phone.png")
            compose.runOnIdle { vm.settings.appearance("dark") }
            capture("ai-usage-dark-phone.png", dark = true)
            val memoryInput = compose.onNodeWithTag("agent-memory-input")
            memoryInput.performScrollTo().performClick().assertIsFocused()
            compose.onNodeWithText(uiString(R.string.research_memory_example)).assertExists()
            // Opening the IME resizes the dialog before Compose scrolls the editor into view.
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
            compose.waitForIdle()
            memoryInput.assertIsDisplayed()
            compose.onNodeWithTag("agent-memory-save").assertIsDisplayed()
            capture("research-memory-input-dark-phone.png", dark = true)
            memoryInput.performTextInput("优先录音室版本")
            memoryInput.assertTextContains("优先录音室版本")
            val field = memoryInput.captureToImage().toPixelMap()
            // Sample where the typed glyphs appear, away from the label, caret and outline.
            val visibleText = (field.height / 2 until field.height * 3 / 4).any { y ->
                (field.height / 2 until minOf(field.height * 2, field.width / 2)).any { x ->
                    field[x, y].luminance() > 0.5f
                }
            }
            assertTrue("The entered preference must be visible inside the field", visibleText)
            capture("research-memory-typed-dark-phone.png", dark = true)
            compose.runOnIdle { vm.settings.appearance("light") }
            capture("research-memory-typed-light-phone.png")
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
            compose.onNodeWithTag("agent-memory-save").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(15_000) { fixture.memoryContent == "优先录音室版本" }
            // Flush focus/IME work before waiting on the follow-up network request.
            compose.waitForIdle()
            compose.waitUntil(15_000) { fixture.requests.count { it.first == "GET /api/v1/agent/memories" } >= 2 }
            compose.waitForIdle()
            val editMemory = uiString(R.string.research_memory_edit_action)
            compose.onNodeWithTag("agent-research").performScrollToNode(hasText(editMemory))
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(editMemory) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(editMemory, substring = false).performScrollTo().performClick()
            compose.onNodeWithTag("agent-memory-input").performScrollTo()
            compose.waitForIdle()
            compose.onNodeWithTag("agent-memory-input").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("agent-memory-input").performTextReplacement("优先原版专辑，保留发行年份")
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
            compose.onNodeWithTag("agent-memory-save").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(15_000) { fixture.memoryContent.contains("保留发行年份") }
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
            val deleteMemory = uiString(R.string.research_memory_delete)
            compose.onNodeWithTag("agent-research").performScrollToNode(hasText(deleteMemory))
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("优先原版专辑，保留发行年份") and !hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(deleteMemory) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasText("优先原版专辑，保留发行年份") and !hasSetTextAction()).assertExists()
            capture("research-memory-phone.png")
            compose.onNodeWithText(deleteMemory, substring = false).performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("agent-memory-delete-confirm").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("agent-memory-delete-confirm").performClick()
            compose.waitUntil(15_000) { fixture.memoryContent.isEmpty() }
            assertTrue(fixture.requests.any { it.first == "PATCH /api/v1/agent/memories/memory-one" && it.second.number("version") >= 2 })
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("agent-memory-delete-confirm").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("agent-research").performScrollToNode(hasTestTag("agent-retention-days"))
            val days = compose.onNodeWithTag("agent-retention-days")
            days.assertTextContains("30").performTextReplacement("366")
            compose.onNodeWithTag("agent-retention-save").assertIsNotEnabled()
            days.performTextReplacement("14")
            compose.onNodeWithTag("agent-retention-save").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(10_000) { fixture.requests.any { it.first == "PUT /api/v1/agent/assistant-preferences" } }
            assertEquals(jsonBody("retention_days" to 14), fixture.requests.single { it.first == "PUT /api/v1/agent/assistant-preferences" }.second)
        } catch (error: Throwable) {
            println("Research fixture requests: ${fixture.requests.map { it.first }}")
            println("Research original failure: ${error.stackTraceToString()}")
            runCatching {
                capture("research-failure-phone.png")
                compose.onAllNodes(isRoot()).onLast().printToLog("ResearchFailure")
            }
            throw error
        } finally { compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() } } }
    }
    @Test fun historyRenameDeleteAndBusyFailurePreserveCurrentConversation() {
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.history = listOf("a", "b").joinToString(prefix = "[", postfix = "]") { id ->
                """{"id":"history-$id","title":"${if (id == "a") "旧名字" else "另一段对话"}","connection_id":null,"messages":[{"id":"message-$id","role":"user","content":"保留内容 $id"}],"runs":[]}"""
            }
            fixture.rejectHistoryDelete = true
            connect(vm, fixture)
            compose.onNodeWithTag("nav-assistant").performClick()
            val usesHistoryDialog = !compose.onNodeWithTag("agent-two-pane").isDisplayed()
            fun openHistoryDialog() {
                val button = hasContentDescription(uiString(R.string.agent_ws_history)) and hasClickAction() and isEnabled()
                compose.waitUntil(15_000) { compose.onAllNodes(button).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(button).performClick()
            }
            if (usesHistoryDialog) openHistoryDialog()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("history-open-history-b").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("history-open-history-b").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("保留内容 b").fetchSemanticsNodes().isNotEmpty() }
            if (usesHistoryDialog) openHistoryDialog()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("history-actions-history-a").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("history-actions-history-a").performClick()
            compose.onNodeWithText(uiString(R.string.agent_ws_rename), substring = false).performClick()
            compose.onNodeWithTag("conversation-title").performTextReplacement("   ")
            compose.onNodeWithText(uiString(R.string.agent_ws_save), substring = false).assertIsNotEnabled()
            compose.onNodeWithTag("conversation-title").performTextReplacement("  夜晚的摇滚歌单  ")
            compose.onNodeWithText(uiString(R.string.agent_ws_save), substring = false).performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("conversation-title").fetchSemanticsNodes().isEmpty() }
            assertEquals("夜晚的摇滚歌单", fixture.requests.single { it.first == "PATCH /api/v1/agent/conversations/history-a" }.second.text("title"))
            compose.onNodeWithText("夜晚的摇滚歌单", substring = false).assertExists()
            capture("history-actions-phone.png")
            compose.onNodeWithTag("history-actions-history-a").performClick()
            compose.onNodeWithText(uiString(R.string.agent_ws_delete), substring = false).performClick()
            compose.onNodeWithText(uiString(R.string.agent_ws_cancel), substring = false).performClick()
            assertFalse(fixture.requests.any { it.first == "DELETE /api/v1/agent/conversations/history-a" })
            compose.onNodeWithTag("history-actions-history-a").performClick()
            compose.onNodeWithText(uiString(R.string.agent_ws_delete), substring = false).performClick()
            compose.onNodeWithText(uiString(R.string.agent_ws_delete), substring = false).performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.agent_plat_err_conversation_busy), substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(uiString(R.string.agent_ws_delete), substring = false).performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("history-open-history-a").fetchSemanticsNodes().isEmpty() }
            if (usesHistoryDialog) {
                compose.onNode(hasText(uiString(R.string.agent_ws_close), substring = false) and hasAnyAncestor(hasTestTag("agent-history-dialog"))).performClick()
            }
            compose.onNodeWithText("保留内容 b", substring = false).assertExists()
            compose.onNodeWithContentDescription(uiString(R.string.agent_ws_more)).performClick()
            compose.onNodeWithText(uiString(R.string.agent_ws_delete), substring = false).performClick()
            compose.onNodeWithText(uiString(R.string.agent_ws_delete), substring = false).performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("保留内容 b").fetchSemanticsNodes().isEmpty() }
            assertEquals(3, fixture.requests.count { it.first.startsWith("DELETE /api/v1/agent/conversations/") })
        } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
    }
    @Test fun inspectionAndScheduleManagementAreNotLoadedOnPhone() {
        val vm = vm()
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            openPreferences()
            compose.onNodeWithTag("agent-tab-tasks").assertDoesNotExist()
            compose.onNodeWithText("开始巡检", substring = false).assertDoesNotExist()
            compose.onNodeWithText("新建计划", substring = false).assertDoesNotExist()
            assertFalse(fixture.requests.any { it.first.endsWith("/agent/tasks") || it.first.endsWith("/agent/schedules") })
        } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
    }
    @Test fun coldInboxShowsOnlyOnePlaceholderAndAllowsAccessibleRefresh() {
        val config = compose.activity.resources.configuration
        if (minOf(config.screenWidthDp, config.screenHeightDp) >= 600) return
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.read = true
            connect(vm, fixture)
            runBlocking { vm.agent.refreshInbox(force = true) }
            vm.agent.reset()
            val first = CountDownLatch(1)
            fixture.inboxRefreshGate = first
            compose.onNodeWithTag("open-notifications").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("agent-skeleton").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("notice-progress").assertDoesNotExist()
            val empty = compose.onNodeWithText(uiString(R.string.agent_ws_empty_notifications_unread))
            empty.assertDoesNotExist()
            capture("phone-notifications-cold.png")
            first.countDown()
            compose.waitUntil(10_000) { vm.agent.inbox.value.supported == true && !vm.agent.inbox.value.loading }
            empty.assertIsDisplayed()
            val retry = CountDownLatch(1)
            fixture.inboxRefreshGate = retry
            val label = uiString(R.string.agent_ws_refresh_notifications)
            val actions = compose.onNodeWithTag("agent-notifications").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsActions.CustomActions]
            compose.runOnIdle { assertTrue(actions.single { it.label == label }.action()) }
            compose.waitUntil(10_000) { vm.agent.inbox.value.loading }
            compose.onNodeWithTag("wildstring-refresh").assertIsDisplayed()
            empty.assertIsDisplayed()
            retry.countDown()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("wildstring-refresh").fetchSemanticsNodes().isEmpty() }
            assertEquals(0, fixture.writes.get())
        } finally {
            fixture.inboxRefreshGate?.countDown()
            compose.runOnIdle { vm.repository.session.invalidate() }
        } }
    }

    @Test fun openingPhoneNotificationsKeepsTheEmptyFilterDuringSyncAndSupportsPull() {
        val config = compose.activity.resources.configuration
        if (minOf(config.screenWidthDp, config.screenHeightDp) >= 600) return
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.read = true
            connect(vm, fixture)
            runBlocking { vm.agent.refreshInbox(force = true) }
            val empty = compose.onNodeWithText(uiString(R.string.agent_ws_empty_notifications_unread))
            val opening = CountDownLatch(1)
            fixture.inboxRefreshGate = opening
            compose.onNodeWithTag("open-notifications").performClick()
            compose.waitUntil(10_000) { vm.agent.inbox.value.loading }
            compose.onNodeWithTag("notice-progress").assertDoesNotExist()
            compose.onNodeWithTag("agent-skeleton").assertDoesNotExist()
            compose.onNodeWithTag("wildstring-refresh").assertDoesNotExist()
            compose.onNodeWithContentDescription(uiString(R.string.agent_ws_refresh_notifications)).assertDoesNotExist()
            val list = compose.onNodeWithTag("agent-notifications")
            val original = empty.assertIsDisplayed().getBoundsInRoot()
            opening.countDown()
            compose.waitUntil(10_000) { !vm.agent.inbox.value.loading }
            assertEquals(original, empty.getBoundsInRoot())

            val pull = CountDownLatch(1)
            fixture.inboxRefreshGate = pull
            list.performTouchInput { swipeDown() }
            compose.waitUntil(10_000) { vm.agent.inbox.value.loading }
            compose.onNodeWithTag("wildstring-refresh").assertIsDisplayed()
            assertEquals(original, empty.getBoundsInRoot())
            pull.countDown()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("wildstring-refresh").fetchSemanticsNodes().isEmpty() }
            assertEquals(0, fixture.writes.get())
        } finally {
            fixture.inboxRefreshGate?.countDown()
            compose.runOnIdle { vm.repository.session.invalidate() }
        } }
    }

    @Test fun markAllReadShowsOneProgressUntilRefreshAndKeepsRowsOnFailure() {
        val vm = vm()
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            val config = compose.activity.resources.configuration
            val popup = config.screenWidthDp >= 600 && config.screenWidthDp > config.screenHeightDp
            if (popup) compose.onNodeWithTag("open-notifications").performClick() else openNotifications()
            // A refresh keeps cached rows visible while the action is disabled.
            val markAllRead = hasText(uiString(R.string.agent_ws_mark_all_read)) and isEnabled()
            compose.waitUntil(15_000) { compose.onNode(markAllRead).isDisplayed() }
            compose.onNodeWithText("新草案待确认").assertExists()
            if (popup) {
                val panel = compose.onNodeWithTag("feature-notifications").fetchSemanticsNode()
                assertTrue(panel.size.width < compose.activity.window.decorView.width * .8f)
                capture("tablet-notifications.png")
            }
            fixture.rejectReadAll = true
            compose.onNode(markAllRead).performClick()
            compose.waitUntil(15_000) { fixture.requests.count { it.first == "POST /api/v1/agent/notifications/read-all" } == 1 }
            compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.agent_plat_err_generic, 500), substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("新草案待确认").assertExists()
            compose.onNodeWithText(uiString(R.string.agent_ws_unread_count, 1)).assertExists()

            fixture.rejectReadAll = false
            val readGate = CountDownLatch(1); val refreshGate = CountDownLatch(1)
            fixture.readAllGate = readGate; fixture.inboxRefreshGate = refreshGate
            compose.onNode(markAllRead).performClick()
            compose.waitUntil(15_000) { fixture.requests.count { it.first == "POST /api/v1/agent/notifications/read-all" } == 2 }
            val progress = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and hasAnyAncestor(hasTestTag("agent-notifications"))
            compose.onAllNodes(progress).assertCountEquals(1)
            compose.onAllNodesWithTag("notice-progress").assertCountEquals(1)
            compose.onNodeWithText(uiString(R.string.agent_ws_marking_read)).assertExists()
            compose.onNodeWithText("新草案待确认").assertExists()
            compose.onNodeWithText(uiString(R.string.agent_ws_mark_all_read)).assertIsNotEnabled()
            readGate.countDown()
            compose.waitUntil(15_000) { vm.agent.inbox.value.loading }
            compose.onAllNodes(progress).assertCountEquals(1)
            compose.onAllNodesWithTag("notice-progress").assertCountEquals(1)
            compose.onNodeWithText(uiString(R.string.agent_ws_marking_read)).assertExists()
            compose.onNodeWithText("新草案待确认").assertExists()
            refreshGate.countDown()
            compose.waitUntil(15_000) { vm.agent.inbox.value.unread == 0 }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("notice-progress").fetchSemanticsNodes().isEmpty() }
            compose.onAllNodes(progress).assertCountEquals(0)
            compose.onNodeWithText(uiString(R.string.agent_ws_empty_notifications_unread)).assertExists()
            compose.onNodeWithTag("notice-filter-read").performClick()
            compose.onNodeWithText("新草案待确认").assertExists()
            assertEquals(2, fixture.requests.count { it.first == "POST /api/v1/agent/notifications/read-all" })

            val manualRefreshGate = CountDownLatch(1)
            fixture.inboxRefreshGate = manualRefreshGate
            val phone = minOf(config.screenWidthDp, config.screenHeightDp) < 600
            val title = compose.onNodeWithText("新草案待确认")
            val original = title.getBoundsInRoot()
            if (phone) {
                compose.onNodeWithTag("agent-notifications").performTouchInput { swipeDown() }
            } else {
                compose.onNodeWithContentDescription(uiString(R.string.agent_ws_refresh_notifications)).performClick()
            }
            compose.waitUntil(15_000) { vm.agent.inbox.value.loading }
            if (phone) {
                val indicator = compose.onNodeWithTag("wildstring-refresh").assertIsDisplayed().getBoundsInRoot()
                assertTrue(indicator.left >= compose.onNodeWithTag("notice-filter-all").getBoundsInRoot().right)
                compose.onNodeWithTag("notice-progress").assertDoesNotExist()
                assertEquals(original, title.getBoundsInRoot())
                capture("notifications-pull.png")
            } else {
                compose.onAllNodes(progress).assertCountEquals(1)
                compose.onAllNodesWithTag("notice-progress").assertCountEquals(1)
                compose.onNodeWithText(uiString(R.string.refreshing)).assertExists()
            }
            title.assertIsDisplayed()
            manualRefreshGate.countDown()
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag("notice-progress") or hasTestTag("wildstring-refresh")).fetchSemanticsNodes().isEmpty()
            }
            assertEquals(original, title.getBoundsInRoot())
        } finally {
            fixture.readAllGate?.countDown(); fixture.inboxRefreshGate?.countDown()
            compose.runOnIdle { vm.repository.session.invalidate() }
        } }
    }
    @Test fun patchPreviewsOnlyAuthorizedAdditionsAndAcceptsReviewedVersion() {
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.replacementDraft = JsonParser.parseString("""
                {"id":"draft-one","kind":"playlist","title":"夜行","before":{"name":"夜行"},
                 "payload":{"operation":"patch","playlist_id":"night","add_track_ids":["denied","song-a"],"remove_track_ids":["song-b"]},
                 "preview_digest":"reviewed","evidence":[]}
            """).asJsonObject
            connect(vm, fixture)
            compose.onNodeWithTag("nav-assistant").performClick()
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("agent-chat-input") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("agent-chat-input").performTextInput("调整夜行歌单")
            compose.onNodeWithTag("agent-chat-send").assertIsEnabled().performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("试听新增").fetchSemanticsNodes().isNotEmpty() }
            val message = fixture.requests.single { it.first.endsWith("/conversation-one/messages") }.second
            assertEquals("auto", message.text("model_role"))
            assertFalse(message.has("connection_id"))
            compose.onNodeWithText("无权访问或不可用").assertExists()
            compose.onNodeWithText("试听新增").performScrollTo().performClick()
            compose.waitUntil(15_000) { vm.state.value.playing && vm.state.value.current?.id == "song-a" }
            compose.onNodeWithText("接到队尾").performScrollTo().performClick()
            compose.waitUntil(15_000) { vm.state.value.queue.map { it.trackId } == listOf("song-a", "song-a") }
            assertFalse(fixture.requests.any { it.first.endsWith("/draft-one/accept") })
            fixture.noticeDraftRevertible = true
            compose.onNodeWithText("接受更改").performScrollTo().performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("已保存").fetchSemanticsNodes().isNotEmpty() }
            assertFalse(fixture.requests.any { it.first.endsWith("/tracks/song-b") })
            assertEquals("reviewed", fixture.requests.single { it.first.endsWith("/draft-one/accept") }.second.text("preview_digest"))
            compose.onNodeWithTag("reply-undo").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("已撤销").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, fixture.requests.count { it.first.endsWith("/draft-one/revert") })
            compose.onNodeWithTag("reply-save").assertDoesNotExist()
        } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
    }
    @Test fun currentTrackRequiresExplicitSelectionAndPromptsProtectInput() {
        val vm = vm()
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            compose.runOnIdle {
                vm.settings.appearance("light")
                vm.play(listOf(Track("song-a", "合成歌曲甲", listOf("合成艺人"), null, 120000)), 0)
            }
            compose.onNodeWithTag("nav-assistant").performClick()
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("assistant-current") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            capture("current-light.png")
            compose.runOnIdle { vm.settings.appearance("dark") }
            capture("current-dark.png", dark = true)
            compose.onNodeWithTag("assistant-current").performClick()
            capture("context-dark.png", dark = true)
            compose.runOnIdle { vm.settings.appearance("light") }
            compose.onNodeWithTag("appearance-light").assertExists()
            capture("context-light.png")
            compose.onNodeWithText("介绍这首歌的风格").performClick()
            compose.onNodeWithTag("agent-chat-input").assertTextContains("介绍这首歌的风格")
            compose.onNodeWithText("推荐相似作品").assertIsNotEnabled()
            compose.onNodeWithTag("assistant-context").performClick()
            compose.onNodeWithTag("assistant-context").assertDoesNotExist()
            assertFalse(fixture.requests.any { it.first.endsWith("/messages") })
        } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
    }
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun composingRewritingAndNewlinesWaitForExplicitSendAndFailureKeepsDraft() {
        val vm = vm()
        Fixture().use { fixture -> try {
            // Only the test IME should own the composing region. Hiding a real keyboard
            // while it attaches can finish composition before the test confirms the candidate.
            val ime = java.util.concurrent.atomic.AtomicReference<InputConnection>()
            compose.runOnIdle {
                compose.activity.setContent {
                    InterceptPlatformTextInput(interceptor = { request, _ ->
                        ime.set(request.createInputConnection(EditorInfo()))
                        awaitCancellation()
                    }) { WildStringApp(vm) }
                }
            }
            connect(vm, fixture)
            val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
            compose.runOnIdle { vm.settings.appearance(theme) }
            compose.onNodeWithTag("nav-assistant").performClick()
            val ready = hasTestTag("agent-chat-input") and isEnabled()
            compose.waitUntil(15_000) { compose.onAllNodes(ready).fetchSemanticsNodes().isNotEmpty() }
            val input = compose.onNodeWithTag("agent-chat-input")
            val send = compose.onNodeWithTag("agent-chat-send")
            input.performClick().assertIsFocused()
            compose.waitUntil(10_000) { ime.get() != null }
            val connection = requireNotNull(ime.get())
            compose.runOnIdle {
                connection.commitText("海边的风", 1)
                connection.setComposingText("hen", 1)
            }
            input.assertTextContains("海边的风hen")
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("agent-chat-send") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            input.performImeAction()
            send.assertIsEnabled()
            compose.runOnIdle { connection.commitText("很轻", 1) }
            input.assertTextContains("海边的风很轻")
            compose.runOnIdle {
                connection.setSelection(4, 6)
                connection.setComposingText("非常", 1)
                connection.setComposingText("非常轻柔", 1)
                connection.commitText("非常轻柔。", 1)
            }
            input.performKeyInput { pressKey(Key.Enter) }
            input.performTextInput("再推荐一首歌")
            val finalText = "海边的风非常轻柔。\n再推荐一首歌"
            input.assertTextContains(finalText)
            auditShot("assistant-rewritten-draft")
            fun messages() = fixture.requests.filter { it.first.endsWith("/messages") }.map { it.second.text("content") }
            assertTrue(messages().isEmpty())

            input.performTextReplacement("海".repeat(8001))
            send.assertIsNotEnabled()
            input.performImeAction()
            assertTrue(messages().isEmpty())
            input.performTextReplacement(finalText)
            fixture.rejectMessage = true
            input.performImeAction()
            compose.waitUntil(15_000) { messages().isNotEmpty() && compose.onAllNodes(ready).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf(finalText), messages())
            input.assertTextContains(finalText)
            fixture.rejectMessage = false
            send.assertIsEnabled().performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("已整理为草案，请查看后确认。").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf(finalText, finalText), messages())
            input.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        } finally { compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() } } }
    }
    @Test fun gapLookupUsesOnlyNamedArtistsAndOffersRetry() {
        val vm = vm()
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
            compose.runOnIdle { vm.settings.appearance(theme) }
            compose.onNodeWithTag("nav-assistant").performClick()
            val input = compose.onNodeWithTag("agent-chat-input")
            fun submit(text: String) {
                compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("agent-chat-input") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                input.performTextReplacement(text)
                compose.onNodeWithTag("agent-chat-send").performClick()
            }
            submit("万能青年旅店的代表作")
            compose.waitUntil(15_000) { compose.onAllNodesWithText("已整理为草案，请查看后确认。").fetchSemanticsNodes().isNotEmpty() }
            assertFalse(fixture.requests.any { it.first.endsWith("/catalog-gaps") })
            submit("许嵩的代表作")
            // A lookup can finish while the assistant is still replacing the draft with its reply.
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText(uiString(R.string.gap_failed)).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasTestTag("agent-chat-input") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("许嵩", fixture.requests.single { it.first.endsWith("/catalog-gaps") }.second.text("artist"))
            auditShot("gap-error")
            compose.onNodeWithText(uiString(R.string.retry)).performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.gap_empty)).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(2, fixture.requests.count { it.first.endsWith("/catalog-gaps") })
            compose.onNodeWithText(uiString(R.string.gap_card_all_collected)).assertDoesNotExist()
            auditShot("gap-empty")
        } finally {
            compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() }
        } }
    }

    @Test fun mobileAssistantNotificationAndConcreteApprovalRoundTrip() {
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.draftActionResponseDelayMs = 350
            connect(vm, fixture)
            openNotifications()
            compose.onNodeWithTag("agent-chat-input").assertDoesNotExist()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("新草案待确认").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("Opening the list is read-only", 0, fixture.writes.get())
            compose.onNodeWithText(uiString(R.string.agent_ws_unread_count, 1)).assertExists()
            capture("agent-notifications-phone.png")
            compose.onNodeWithTag("notice-read-notice-one").performClick()
            compose.waitUntil(15_000) { vm.agent.inbox.value.unread == 0 }
            compose.onNodeWithText(uiString(R.string.agent_ws_empty_notifications_unread)).assertExists()
            compose.onNodeWithText(uiString(R.string.agent_ws_mark_all_read)).assertDoesNotExist()
            compose.runOnIdle { vm.settings.appearance("dark") }
            capture("agent-notifications-empty-dark-phone.png", dark = true)
            compose.runOnIdle { vm.settings.appearance("system") }
            compose.onNodeWithText("新草案待确认").assertDoesNotExist()
            compose.onNodeWithTag("notice-filter-read").performClick()
            compose.onNodeWithText("新草案待确认").assertExists()
            assertEquals("History filtering must not write", 1, fixture.writes.get())
            closeNotifications()
            compose.onNodeWithTag("nav-assistant").performClick()
            // Wait for the actual editor to leave its loading/disabled state.
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("agent-chat-input") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("agent-chat-input").performTextInput("整理很久没听的收藏")
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
            compose.onNodeWithTag("agent-chat-send").assertIsEnabled().performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("已整理为草案，请查看后确认。").fetchSemanticsNodes().isNotEmpty() }
            compose.activityRule.scenario.onActivity { activity -> androidx.core.view.WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(androidx.core.view.WindowInsetsCompat.Type.ime()) }
            compose.waitUntil(15_000) { compose.onAllNodesWithText("合成歌曲甲").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("查看草案详情").performScrollTo()
            capture("agent-chat-phone.png")
            compose.runOnIdle { vm.settings.appearance("dark") }
            compose.onNodeWithTag("appearance-dark").assertExists()
            capture("agent-chat-dark-phone.png", dark = true)
            compose.runOnIdle { vm.settings.appearance("system") }
            compose.onNodeWithText("查看草案详情").performScrollTo().performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("久未听的收藏").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(15_000) { compose.onAllNodesWithText("1. 合成歌曲甲").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("原歌单 → 重新听见").assertExists()
            compose.onNodeWithText("library · 从本人收藏挑选").assertExists()
            assertEquals("pending", fixture.status)
            compose.onNodeWithText(uiString(R.string.agent_ws_reject)).performClick()
            compose.onNodeWithTag("draft-confirm-reject").assertIsDisplayed()
            compose.onNodeWithTag("draft-confirm").assertDoesNotExist()
            compose.onNodeWithText(uiString(R.string.agent_ws_cancel)).performClick()
            assertFalse(fixture.requests.any { it.first.endsWith("/draft-one/reject") })
            fixture.noticeDraftStatus = "applied"
            fixture.noticeDraftRevertible = true
            compose.onNodeWithTag("draft-confirm").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("已应用").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("applied", fixture.status)
            compose.onAllNodesWithText("已应用").onFirst().assertExists()
            assertEquals(1, fixture.requests.count { it.first.endsWith("/draft-one/accept") })
            capture("agent-draft-phone.png")
            compose.onNodeWithTag("draft-revert").performClick()
            compose.onNodeWithTag("draft-revert-confirm").assertIsDisplayed()
            compose.onNodeWithTag("draft-revert").assertDoesNotExist()
            compose.onNodeWithText(uiString(R.string.agent_ws_cancel)).performClick()
            assertFalse(fixture.requests.any { it.first.endsWith("/draft-one/revert") })
            compose.onNodeWithText("关闭", useUnmergedTree = true).performClick()
            compose.onNodeWithTag("draft-open-draft-one").assertDoesNotExist()
            compose.onNodeWithTag("draft-filter-history").performClick()
            compose.onNodeWithTag("draft-open-draft-one").assertExists()
            capture("agent-processed-history-phone.png")
        } finally { compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() } } }
    }
    @Test fun metadataArtworkAndLyricCandidatesAreHandledOnWebOnly() {
        val vm = vm()
        for (kind in listOf("metadata", "metadata_batch", "lyrics_batch", "lyrics", "cover", "intake")) {
            Fixture().use { fixture -> try {
                fixture.replacementDraft = JsonParser.parseString("""{"id":"draft-one","kind":"$kind","title":"资料候选","payload":{},"before":{},"evidence":[],"status":"pending","version":1}""").asJsonObject
                connect(vm, fixture)
                openNotifications()
                compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.agent_ws_view_draft)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.agent_ws_view_draft)).performClick()
                compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.manage_on_web)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("draft-confirm").assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.agent_ws_reject), substring = false).assertDoesNotExist()
                assertEquals("pending", fixture.status)
                assertFalse(fixture.requests.any { it.first.endsWith("/draft-one/accept") || it.first.endsWith("/draft-one/reject") || it.first.endsWith("/draft-one/cover-preview") })
                compose.onNodeWithText(uiString(R.string.review_web)).assertHasClickAction()
                compose.onNodeWithText(uiString(R.string.review_copy)).assertHasClickAction()
                if (kind == "lyrics") capture("candidate-web-only-phone.png")
                compose.onNodeWithText(uiString(R.string.close), substring = false).performClick()
                closeNotifications()
            } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
        }
    }
    @Test fun albumDescriptionReviewApprovesAppliesAndReverts() {
        val vm = vm()
        Fixture().use { fixture ->
            try {
                val digest = "c".repeat(64)
                fixture.noticeDraftRevertible = true
                fixture.replacementDraft = JsonParser.parseString("""{"id":"draft-one","kind":"album_metadata","title":"晚风",
                    "payload":{"album_id":"a","metadata_version":2,"description":"新录音"},
                    "before":{"album_id":"a","album_title":"山间录音","artists":["青山","河岸"],"description":"旧录音","metadata_version":2},
                    "preview_digest":"$digest","evidence":[]}""").asJsonObject
                connect(vm, fixture)
                openNotifications()
                compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.agent_ws_view_draft)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.agent_ws_view_draft)).performClick()
                compose.waitUntil(15_000) { compose.onAllNodesWithText("新录音").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("旧录音").assertExists()
                compose.onNodeWithTag("album-draft-target").assertTextContains("山间录音 · 青山 / 河岸 · a", substring = true)
                auditShot("album-draft")
                compose.onNodeWithTag("draft-confirm").performClick()
                compose.waitUntil(15_000) { compose.onAllNodes(hasText(uiString(R.string.books_candidate_apply)) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("draft-confirm").performClick()
                compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("draft-revert") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                val mutations = fixture.requests.filter { it.first.contains("/draft-one/") }
                assertEquals(listOf("approve", "apply"), mutations.map { it.first.substringAfterLast('/') })
                assertEquals(listOf(1L, 2L), mutations.map { it.second.number("version") })
                assertTrue(mutations.all { it.second.text("preview_digest") == digest })
                assertTrue(mutations.last().second.text("idempotency_key").isNotBlank())
                compose.onNodeWithTag("draft-revert").performClick()
                compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("draft-revert-confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("draft-revert-confirm").performClick()
                compose.waitUntil(15_000) { fixture.status == "reverted" }
            } finally { compose.runOnIdle { vm.repository.session.invalidate() } }
        }
    }

    @Test fun bookCurationAndRuleDraftsShowSummaryOnMobileWithoutMutation() {
        val vm = vm()
        val samples = listOf(
             Triple(
                """{"id":"draft-one","kind":"book_curation","title":"修正盗墓笔记1","before":{"book_title":"盗墓笔记1"},"payload":{"metadata":{"series_name":"盗墓笔记"},"chapters":[{"chapter_index":0}],"skipped_files":[]},"evidence":[],"status":"pending","version":1}""",
                listOf(
                    uiString(R.string.agent_ws_draft_kind_book_curation),
                    uiString(R.string.agent_ws_book_curation_changes, 1, 1, 0),
                ),
                false,
            ),
            Triple(
                """{"id":"draft-one","kind":"book_curation_batch","title":"整批系列对齐","before":{"items":[{"book_id":"b1","book_title":"卷一"},{"book_id":"b2","book_title":"卷二"}]},"payload":{"items":[{},{}]},"evidence":[],"status":"pending","version":1}""",
                listOf(
                    uiString(R.string.agent_ws_draft_kind_book_curation_batch),
                    uiString(R.string.agent_ws_book_batch_count, 2),
                    uiString(R.string.agent_ws_book_batch_sample, "卷一 · 卷二"),
                ),
                false,
            ),
            Triple(
                """{"id":"draft-one","kind":"book_rule","title":"系列识别规则","before":{"library_name":"有声小说"},"payload":{"library_id":"lib-audio","proposed_rules":{"series_aliases":{"盗笔":"盗墓笔记"},"noise_words":["全本"]},"apply_to_existing":true,"book_ids":["b1","b2"]},"evidence":[],"status":"pending","version":1}""",
                listOf(
                    uiString(R.string.agent_ws_draft_kind_book_rule),
                    uiString(R.string.agent_ws_book_rule_library, "有声小说"),
                    uiString(R.string.agent_ws_book_rule_summary, 1, 1),
                    uiString(R.string.agent_ws_book_rule_apply_existing, 2),
                ),
                true,
            ),
        )
        for ((draftJson, expectedLines, shouldCapture) in samples) {
            Fixture().use { fixture -> try {
                fixture.replacementDraft = JsonParser.parseString(draftJson).asJsonObject
                connect(vm, fixture)
                openNotifications()
                compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.agent_ws_view_draft)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(uiString(R.string.agent_ws_view_draft)).performClick()
                compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.book_curation_review_on_web)).fetchSemanticsNodes().isNotEmpty() }
                expectedLines.forEach { expected ->
                    compose.onAllNodesWithText(expected).onFirst().assertIsDisplayed()
                }
                compose.onNodeWithTag("draft-confirm").assertDoesNotExist()
                compose.onNodeWithText(uiString(R.string.agent_ws_reject), substring = false).assertDoesNotExist()
                assertEquals("pending", fixture.status)
                assertFalse(fixture.requests.any { it.first.endsWith("/draft-one/accept") || it.first.endsWith("/draft-one/reject") })
                compose.onNodeWithText(uiString(R.string.review_web)).assertHasClickAction()
                if (shouldCapture) {
                    compose.runOnIdle { vm.settings.appearance("light") }
                    capture("handoff-light.png")
                    compose.runOnIdle { vm.settings.appearance("dark") }
                    capture("handoff-dark.png", dark = true)
                    compose.onNodeWithText(uiString(R.string.review_copy)).performClick()
                    compose.onNodeWithText(uiString(R.string.review_copied)).assertExists()
                    compose.runOnIdle { vm.settings.appearance("system") }
                }
                compose.onNodeWithText(uiString(R.string.close), substring = false).performClick()
                closeNotifications()
            } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
        }
    }
    private fun capture(name: String, dark: Boolean = false) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(350, 5_000)
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { java.io.File(it) } ?: instrumentation.targetContext.getExternalFilesDir(null)!!
        directory.mkdirs()
        val deadline = android.os.SystemClock.elapsedRealtime() + 5000
        while (true) {
            val image = instrumentation.uiAutomation.takeScreenshot()!!
            // A wide soft keyboard can cover the midpoint of the screenshot.
            val pixel = image.getPixel(5, image.height / 4)
            val presentedDark = android.graphics.Color.red(pixel) < 80 && android.graphics.Color.green(pixel) < 80 && android.graphics.Color.blue(pixel) < 80
            if (!dark || presentedDark) {
                java.io.File(directory, name).outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle(); return
            }
            image.recycle(); check(android.os.SystemClock.elapsedRealtime() < deadline) { "Dark theme has not reached the compositor" }
            android.os.SystemClock.sleep(40)
        }
    }
    @Test fun oldServerReportsUnavailableWithoutMarkingNotificationsRead() {
        val vm = vm()
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            fixture.server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = fixture.json("""{"detail":"not_found"}""").setResponseCode(404) }
            runBlocking { vm.agent.refreshInbox(force = true) }
            assertEquals(false, vm.agent.inbox.value.supported)
            assertTrue(vm.agent.inbox.value.error!!.contains(uiString(R.string.agent_plat_err_status_404)))
            assertFalse(vm.agent.inbox.value.error!!.contains(fixture.trace))
            assertNull(vm.agent.inbox.value.diagnostic)
            assertEquals(0, fixture.writes.get())
        } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
    }
    @Test fun inboxOffersCopyOnlyForServiceFailures() {
        val vm = vm()
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            val status = java.util.concurrent.atomic.AtomicInteger(503)
            fixture.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    fixture.json("""{"detail":"temporary_unavailable"}""").setResponseCode(status.get())
            }
            openNotifications()
            runBlocking { vm.agent.refreshInbox(force = true) }
            val copy = uiString(R.string.diagnostic_copy)
            compose.waitUntil(10_000) { compose.onNodeWithText(copy).isDisplayed() }
            compose.onNodeWithText(copy).assertIsDisplayed()
            compose.onNodeWithText(fixture.trace, substring = true).assertDoesNotExist()
            capture("inbox-service.png")
            compose.onNodeWithText(copy).performClick()
            val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)
            assertEquals(fixture.trace, clipboard.primaryClip!!.getItemAt(0).text.toString())
            status.set(403)
            runBlocking { vm.agent.refreshInbox(force = true) }
            compose.onNodeWithText(uiString(R.string.agent_plat_err_status_403)).assertIsDisplayed()
            compose.onNodeWithText(copy).assertDoesNotExist()
            compose.onNodeWithText(uiString(R.string.copied)).assertDoesNotExist()
            compose.onNodeWithText(fixture.trace, substring = true).assertDoesNotExist()
            capture("inbox-permission.png")
        } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
    }
    @Test fun playbackDiagnosticsCanBeCopiedWithoutLibraryOrCredentials() {
        val vm = vm()
        Fixture().use { fixture -> try {
            connect(vm, fixture)
            compose.onNodeWithContentDescription(uiString(R.string.settings_title)).performClick()
            compose.onNodeWithTag("setting-category-playback").performScrollTo().performClick()
            compose.onNodeWithText(compose.activity.getString(R.string.settings_diagnostics)).performScrollTo().performClick()
            compose.onNodeWithTag("playback-diagnostics").assertExists()
            compose.onNodeWithTag("copy-playback-diagnostics").performClick()
            val copied = compose.runOnIdle {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                context.getSystemService(android.content.ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
            }
            assertTrue(copied.contains("platform_duration_ms")); assertFalse(copied.contains("alice"))
            assertFalse(copied.contains("wildstring_session")); assertFalse(copied.contains("http://"))
        } finally { compose.runOnIdle { vm.repository.session.invalidate() } } }
    }
    @Test fun appliedRevertibleNotificationShowsChangeSummaryAndSupportsRevert() {
        val vm = vm()
        fun captureBothThemes(name: String) {
            compose.runOnIdle { vm.settings.appearance("dark") }
            capture("$name-dark.png", dark = true)
            compose.runOnIdle { vm.settings.appearance("light") }
            capture("$name-light.png")
        }

        Fixture().use { fixture -> try {
            fixture.status = "applied"
            fixture.version = 1
            fixture.noticeEventType = "draft.applied"
            fixture.noticeTitle = "曲库整理已自动应用"
            fixture.noticeSummary = "合并李志专辑为双碟专辑"
            fixture.noticeDraftStatus = "applied"
            fixture.noticeDraftRevertible = true
            fixture.replacementDraft = JsonParser.parseString(
                """{"id":"draft-one","kind":"metadata_batch","title":"合并李志专辑","payload":{"items":[{"overrides":{"album":"Best Selection"}},{"overrides":{"disc_number":2}}]},"before":{},"evidence":[],"result":{"track_count":20,"application_mode":"automatic"},"status":"applied","version":1,"revertible":true}"""
            ).asJsonObject
            connect(vm, fixture)
            openNotifications()
            compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.agent_ws_view_change)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(uiString(R.string.agent_ws_view_draft)).assertDoesNotExist()
            compose.onNodeWithTag("notice-revert-notice-one").assertExists()
            captureBothThemes("notice-revert-list")

            compose.onNodeWithText(uiString(R.string.agent_ws_view_change)).performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.agent_ws_change_track_count, 20)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(uiString(R.string.manage_on_web)).assertDoesNotExist()
            captureBothThemes("notice-change-summary")
            compose.onNodeWithTag("draft-revert").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("draft-revert-confirm").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("draft-revert").assertDoesNotExist()
            captureBothThemes("notice-revert-confirm")
            compose.onNodeWithTag("draft-revert-confirm").performClick()
            compose.waitUntil(15_000) { fixture.status == "reverted" }
            compose.waitUntil(15_000) { compose.onAllNodesWithText(uiString(R.string.agent_ws_draft_status_reverted)).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, fixture.requests.count { it.first.endsWith("/draft-one/revert") && it.second.number("version") == 1L })
        } finally { compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() } } }
    }

    @Test fun assistantArchiveCardsPlayOnlyAccessibleTracks() {
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.archiveHits = """[
                {"kind":"podcast","podcast_id":"p","podcast_title":"在路上","episode_id":"e","episode_title":"冬天","speaker":"林岸","start_sec":65.25,"snippet":"城郊、车站和雪。"},
                {"kind":"audiobook","book_id":"b","book_title":"雪夜","chapter_index":1,"chapter_title":"归途","start_sec":75,"snippet":"暮色渐深。"},
                {"kind":"note","format":"pdf","book_id":"b","book_title":"漠河","page":9,"snippet":"第九页的笔记。"},
                {"kind":"podcast","podcast_id":"p","podcast_title":"在路上","episode_id":"other","episode_title":"初雪","snippet":"冬日来信。"},
                {"kind":"lyrics","track_id":"denied","title":"暂不可用","artist":"林岸","album_id":"a","snippet":"旧记录。"},
                {"kind":"lyrics","track_id":"song-a","title":"合成歌曲甲","artist":"合成艺人","album_id":"a","start_ms":3750,"snippet":"匹配到一条歌词。"}
            ]"""
            connect(vm, fixture)
            val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
            compose.runOnIdle { vm.settings.appearance(theme) }
            compose.onNodeWithTag("nav-assistant").performClick()
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("agent-chat-input") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("agent-chat-input").performTextReplacement("回顾冬天")
            compose.onNodeWithTag("agent-chat-send").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("archive-open-podcast-0").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("在路上 · 冬天 · 林岸").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("archive-open-podcast-0").assertTextContains(uiString(R.string.archive_play_at, "01:05"))
            compose.onNodeWithTag("archive-open-audiobook-1").assertTextContains(uiString(R.string.archive_play_at, "01:15"))
            compose.onNodeWithTag("archive-open-note-2").assertTextContains(uiString(R.string.archive_open_page))
            compose.onNodeWithTag("archive-open-podcast-3").assertTextContains(uiString(R.string.archive_play_episode))
            auditShot("assistant-archive", settle = true)
            val queue = vm.state.value.queue
            compose.onNodeWithTag("archive-open-lyrics-4").performScrollTo().performClick()
            compose.waitUntil(10_000) { vm.state.value.mutationMessage == uiString(R.string.archive_access_denied) }
            assertTrue(fixture.requests.any { it.first == "GET /api/v1/tracks/denied" })
            assertEquals(queue, vm.state.value.queue)
            compose.onNodeWithTag("archive-open-lyrics-5").performScrollTo().performClick()
            compose.waitUntil(15_000) {
                compose.runOnIdle {
                    vm.state.value.current?.id == "song-a" &&
                        vm.controller?.let { it.isPlaying && it.currentPosition in 3750..5999 } == true
                }
            }
            assertTrue(fixture.requests.any { it.first == "GET /api/v1/tracks/song-a" })
            assertFalse(fixture.requests.any { it.first.contains("denied/stream") })
        } finally {
            compose.runOnIdle {
                vm.controller?.pause()
                vm.controller?.clearMediaItems()
                vm.settings.appearance("system")
                vm.repository.session.invalidate()
            }
        } }
    }

    private fun openChannels(vm: MusicViewModel, fixture: Fixture) {
        connect(vm, fixture)
        val theme = InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light"
        compose.runOnIdle { vm.settings.appearance(theme) }
        openPreferences()
        compose.onNodeWithText(uiString(R.string.settings_notifications)).performScrollTo().performClick()
        val loaded = fixture.targets.keys.firstOrNull()?.let { hasTestTag("channel-test-$it") }
            ?: hasText(uiString(R.string.agent_ws_no_targets))
        compose.waitUntil(10_000) { compose.onAllNodes(loaded).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun channelControl(tag: String): SemanticsNodeInteraction {
        compose.onNodeWithTag("agent-channels").performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag).performScrollTo()
    }

    @Test fun disabledChannelAndLocalizedDeliveryFailure() {
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.targets["zhi"] = jsonBody("id" to "zhi", "kind" to "zhi", "name" to "随身听",
                "verified" to true, "enabled" to false, "version" to 4)
            fixture.targets["webhook"] = jsonBody("id" to "webhook", "kind" to "webhook", "name" to "家庭服务器",
                "verified" to true, "enabled" to true, "version" to 1)
            fixture.rejectChannelTest = true
            fixture.deliveries = """[{"id":"d1","target_name":"家庭服务器","target_kind":"webhook","status":"failed","error_code":"unknown_service_code","attempt":1}]"""
            openChannels(vm, fixture)
            compose.onNodeWithTag("channel-test-zhi").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithTag("channel-test-webhook").assertIsEnabled().performClick()
            val message = uiString(R.string.push_error_rejected)
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(message).assertIsDisplayed()
            compose.onNodeWithTag("channel-test-zhi").assertIsNotEnabled()
            compose.onNodeWithTag("channel-test-webhook").assertIsEnabled()
            compose.onNodeWithText("webhook_rejected", substring = true).assertDoesNotExist()
            auditShot("wave9f-channels", settle = true)
            channelControl("delivery-retry-d1").assertIsDisplayed()
            compose.onNodeWithText(uiString(R.string.push_error_delivery)).assertIsDisplayed()
            compose.onNodeWithText("unknown_service_code", substring = true).assertDoesNotExist()
            auditShot("wave9f-delivery", settle = true)
            assertFalse(fixture.requests.any { it.first.endsWith("/zhi/test") })
        } finally { compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() } } }
    }

    @Test fun notificationTargetsProtectCredentialsAndVerifyTelegram() {
        val vm = vm()
        Fixture().use { fixture -> try {
            openChannels(vm, fixture)
            assertFalse(fixture.requests.any { it.first.endsWith("/telegram-targets") })
            auditShot("channels-empty", settle = true)
            val base = "/api/v1/agent/notification-targets"
            fun input(field: String, value: String) {
                compose.onNodeWithTag("channel-$field").performScrollTo()
                    .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)).performTextReplacement(value)
            }
            fun awaitReady(tag: String) {
                compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            }
            fun create(kind: String): JsonObject {
                compose.onNodeWithTag("channel-create").assertIsEnabled().performClick()
                awaitReady("channel-test-$kind")
                return fixture.requests.single { it.first == "POST $base" && it.second.text("kind") == kind }.second
            }
            compose.onNodeWithTag("channel-add").performClick()
            compose.onNodeWithTag("channel-server_url").assertTextContains("https://push.qingmuhy.com")
            compose.onNodeWithTag("channel-create").assertIsNotEnabled()
            auditShot("channel-zhi", settle = true)
            compose.onNodeWithTag("channel-name").performTextReplacement("随身听")
            input("target_key", "synthetic-topic")
            input("aes_key", "synthetic-encryption")
            val zhi = create("zhi")
            assertTrue(zhi.flag("enabled"))
            assertEquals("随身听", zhi.text("name"))
            compose.onNodeWithText("吱 Zhi · ${uiString(R.string.push_enabled)}").assertExists()
            assertEquals("synthetic-topic", zhi.text("target_key"))
            assertEquals("synthetic-encryption", zhi.text("aes_key"))
            compose.onNodeWithTag("channel-test-zhi").performClick()
            compose.waitUntil(10_000) { fixture.requests.any { it.first == "POST $base/zhi/test" } }
            awaitReady("channel-add")
            compose.onNodeWithTag("channel-add").performClick()
            input("target_key", "never-forward-this-key")
            compose.onNodeWithTag("channel-kind-webhook").performScrollTo().performClick()
            compose.onNodeWithTag("channel-name").performTextReplacement("家庭服务器")
            val url = "https://example.test/" + "path".repeat(500)
            input("webhook_url", url)
            input("secret", "synthetic-signature")
            input("bearer_token", "synthetic-bearer")
            compose.onNodeWithTag("channel-direct").performScrollTo().performClick()
            compose.onNodeWithTag("channel-create").assertIsDisplayed()
            auditShot("channel-webhook", settle = true)
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val originalFlags = automation.serviceInfo.flags
            try {
                automation.serviceInfo = automation.serviceInfo.apply {
                    flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                }
                val keyboard = automation.windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                if (keyboard != null) {
                    val bounds = android.graphics.Rect().also(keyboard::getBoundsInScreen)
                    val save = compose.onNodeWithTag("channel-create").fetchSemanticsNode()
                    assertTrue("Save action must stay above the keyboard", save.positionOnScreen.y + save.boundsInRoot.height <= bounds.top)
                }
            } finally { automation.serviceInfo = automation.serviceInfo.apply { flags = originalFlags } }
            val webhook = create("webhook")
            assertFalse(webhook.has("target_key"))
            assertEquals(url, webhook.text("webhook_url"))
            assertEquals("direct", webhook.text("proxy_mode"))
            compose.onNodeWithText("Webhook · ${uiString(R.string.push_enabled)}").assertExists()
            compose.onNodeWithTag("channel-test-webhook").performClick()
            compose.waitUntil(10_000) { fixture.requests.any { it.first == "POST $base/webhook/test" } }
            assertFalse(fixture.requests.any { it.first.endsWith("/verify-send") })
            awaitReady("channel-add")
            compose.onNodeWithTag("channel-add").performClick()
            compose.onNodeWithTag("channel-kind-telegram").performScrollTo().performClick()
            compose.onNodeWithTag("channel-name").performTextReplacement("私人消息")
            input("bot_token", "synthetic-bot")
            input("chat_id", "-1234")
            input("topic_id", "9")
            assertEquals(9L, create("telegram").number("topic_id"))
            compose.onNodeWithText(uiString(R.string.push_pending), substring = true).assertExists()
            compose.onNodeWithTag("channel-test-telegram").performScrollTo().performClick()
            awaitReady("channel-code")
            compose.onNodeWithTag("channel-code").performTextReplacement("584218")
            compose.onNodeWithText(uiString(R.string.agent_ws_verify_and_enable)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("channel-code").fetchSemanticsNodes().isEmpty() }
            assertTrue(fixture.requests.any { it.first == "POST $base/telegram/verify-send" })
            assertEquals("584218", fixture.requests.single { it.first == "POST $base/telegram/verify" }.second.text("code"))
            awaitReady("channel-more-zhi")
            compose.onNodeWithText("Telegram · ${uiString(R.string.push_enabled)}").assertExists()
            compose.onNodeWithTag("channel-more-zhi").performClick()
            compose.onNodeWithText(uiString(R.string.agent_ws_disable)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.push_disabled), substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("channel-test-zhi").assertIsNotEnabled()
            assertEquals(jsonBody("enabled" to false, "version" to 4), fixture.requests.single { it.first == "PATCH $base/zhi" }.second)
            for (secret in listOf("hidden-server-secret", "hidden.example", "synthetic-", "never-forward-this-key")) {
                compose.onNodeWithText(secret, substring = true).assertDoesNotExist()
            }
            auditShot("channels-configured", settle = true)
            compose.onNodeWithTag("channel-more-webhook").performClick()
            compose.onNodeWithText(uiString(R.string.delete)).performClick()
            compose.onNodeWithTag("channel-delete-confirm").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("channel-test-webhook").fetchSemanticsNodes().isEmpty() }
            assertTrue(fixture.requests.any { it.first == "DELETE $base/webhook" })
        } finally { compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() } } }
    }

    @Test fun notificationPreferencesSaveIndependentlyAndRetryDelivery() {
        val vm = vm()
        Fixture().use { fixture -> try {
            fixture.deliveries = """[{"id":"d1","target_name":"东岸","target_kind":"webhook","created_at":"2026-11-01T11:52:00Z","status":"unknown","error_code":"channel_timeout","attempt":2}]"""
            openChannels(vm, fixture)
            channelControl("channel-outbound").assertIsOff().performClick()
            channelControl("channel-level-warning").performClick()
            channelControl("channel-event-task.failed").assertIsOff().performClick()
            channelControl("channel-start").performTextReplacement("22:00")
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 5_000)
            channelControl("channel-save-quiet").assertIsNotEnabled()
            channelControl("channel-save-subscription").performClick()
            fun writes() = fixture.requests.filter { it.first == "PUT /api/v1/agent/notification-preferences" }.map { it.second }
            compose.waitUntil(10_000) { writes().size == 1 }
            val subscription = writes().single()
            assertTrue(subscription.flag("outbound_enabled") && subscription.flag("telegram_enabled"))
            assertEquals("warning", subscription.text("min_severity"))
            assertEquals(jsonStrings(listOf("draft.pending", "task.failed")), subscription["event_types"])
            assertTrue(subscription["quiet_start"].isJsonNull)
            channelControl("channel-outbound").assertIsOn()
            auditShot("channel-subscription", settle = true)
            channelControl("channel-start").assertTextContains("22:00")
            channelControl("channel-end").performTextReplacement("07:00")
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 5_000)
            channelControl("channel-save-quiet").assertIsEnabled().performClick()
            compose.waitUntil(10_000) { writes().size == 2 }
            val quiet = writes().last()
            assertEquals("22:00", quiet.text("quiet_start"))
            assertEquals("07:00", quiet.text("quiet_end"))
            assertEquals(subscription["event_types"], quiet["event_types"])
            assertTrue(quiet.flag("outbound_enabled") && quiet.flag("telegram_enabled"))
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("channel-save-quiet") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            channelControl("channel-start").assertIsDisplayed()
            auditShot("channel-quiet", settle = true)
            channelControl("delivery-retry-d1").assertIsDisplayed()
            compose.onNodeWithText("东岸").assertExists()
            compose.onNodeWithText("Webhook", substring = true).assertExists()
            compose.onNodeWithText(uiString(R.string.push_error_timeout)).assertExists()
            compose.onNodeWithText("channel_timeout", substring = true).assertDoesNotExist()
            auditShot("channel-deliveries", settle = true)
            compose.onNodeWithTag("delivery-retry-d1").performClick()
            compose.onNodeWithText(uiString(R.string.push_unknown_retry)).assertIsDisplayed()
            assertFalse(fixture.requests.any { it.first.endsWith("/retry") })
            compose.onNodeWithText(uiString(R.string.agent_ws_confirm_retry)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(uiString(R.string.push_no_deliveries)).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(fixture.requests.single { it.first == "POST /api/v1/agent/deliveries/d1/retry" }.second.flag("acknowledge_unknown"))
        } finally { compose.runOnIdle { vm.settings.appearance("system"); vm.repository.session.invalidate() } } }
    }
}
