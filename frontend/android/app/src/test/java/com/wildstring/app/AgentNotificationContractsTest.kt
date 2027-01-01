package com.wildstring.app

import com.google.gson.JsonParser
import com.wildstring.app.data.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class AgentNotificationContractsTest {
    @Test fun onlyVerifiedEnabledTargetsCanBeTestedButTelegramCanStillRequestItsCode() {
        for (kind in listOf("telegram", "webhook", "zhi")) {
            val target = jsonBody("kind" to kind, "verified" to true, "enabled" to true)
            assertEquals(ChannelAction.Test, target.channelAction())
            target.addProperty("enabled", false)
            assertEquals(ChannelAction.Disabled, target.channelAction())
            target.addProperty("verified", false)
            assertEquals(if (kind == "telegram") ChannelAction.Verify else ChannelAction.Disabled, target.channelAction())
        }
    }

    @Test fun channelAndDeliveryFailuresUseLocalizedMessagesBeforeGenericStatusErrors() {
        for ((code, expected) in mapOf(
            "notification_verification_not_required" to "此渠道无需验证。",
            "notification_target_disabled" to "此渠道已停用，请先启用。",
            "notification_target_not_found" to "找不到此渠道，请刷新列表。",
            "webhook_rejected" to "接收端拒绝了推送，请检查渠道地址和凭据。",
            "channel_timeout" to "推送请求超时，请先检查接收端是否收到通知。",
            "telegram_rate_limited" to "推送过于频繁，请稍后重试。",
        )) {
            assertEquals(expected, friendlyError(AgentApiException(409, code, null)))
        }
        for (kind in listOf("telegram", "webhook", "zhi")) {
            assertEquals(R.string.push_error_unknown, notificationErrorResource("${kind}_outcome_unknown"))
        }
        assertNull(notificationErrorResource("private_service_detail"))
        assertFalse(agentError(422, "private_service_detail").contains("private_service_detail"))
    }

    @Test fun creationOnlySendsCredentialsOfTheSelectedChannel() = runBlocking {
        val fields = mapOf(
            "server_url" to "https://push.example.test", "target_key" to "device", "aes_key" to "synthetic-aes",
            "webhook_url" to "https://hook.example.test/path", "secret" to "synthetic-signature", "bearer_token" to "synthetic-bearer",
            "bot_token" to "synthetic-bot", "chat_id" to "-42", "topic_id" to "8",
        )
        MockWebServer().use { server ->
            server.start()
            val base = server.url("/api/v1/agent/")
            val api = Retrofit.Builder().baseUrl(base)
                .addConverterFactory(GsonConverterFactory.create(networkGson())).build().create(Api::class.java)
            for ((kind, keys) in listOf(
                "zhi" to setOf("server_url", "target_key", "aes_key"),
                "webhook" to setOf("webhook_url", "secret", "bearer_token"),
                "telegram" to setOf("bot_token", "chat_id", "topic_id"),
            )) {
                server.enqueue(MockResponse().setBody("{}"))
                api.agentPost(base.resolve(NOTIFICATION_TARGETS).toString(), notificationTarget(kind, " River ", true, fields))
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v1/agent/notification-targets", request.path)
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                assertEquals(keys + setOf("name", "kind", "proxy_mode", "enabled"), body.keySet())
                assertEquals("River", body.text("name"))
                assertEquals(kind, body.text("kind"))
                assertEquals("direct", body.text("proxy_mode"))
                assertEquals(kind != "telegram", body.flag("enabled"))
                for (key in keys) assertEquals(fields.getValue(key), body.text(key))
                if (kind == "telegram") assertTrue(body.getAsJsonPrimitive("topic_id").isNumber)
            }
        }
        val zhi = notificationTarget("zhi", "Zhi", false, fields + ("aes_key" to "  "))
        assertFalse(zhi.has("aes_key"))
        assertEquals("inherit", zhi.text("proxy_mode"))
    }

    @Test fun outboundIsAuthoritativeAndQuietTimesAreAPair() {
        val saved = JsonParser.parseString("""
            {"outbound_enabled":false,"telegram_enabled":true,"min_severity":"warning","event_types":["task.failed"],
             "quiet_start":null,"quiet_end":null,"timezone":"Asia/Shanghai"}
        """).asJsonObject
        val subscription = NotificationSubscription(saved)
        val quiet = QuietHours(saved)
        assertFalse(subscription.enabled)
        assertTrue(quiet.valid)
        assertFalse(quiet.copy(start = "22:00").valid)
        assertFalse(quiet.copy(start = "22:00", end = "24:01").valid)
        assertTrue(quiet.copy(start = "22:00", end = "07:00").valid)
        for (enabled in listOf(false, true)) {
            val body = notificationPreferences(subscription.copy(enabled = enabled), quiet)
            assertEquals(enabled, body.flag("outbound_enabled"))
            assertEquals(enabled, body.flag("telegram_enabled"))
            assertTrue(body["quiet_start"].isJsonNull && body["quiet_end"].isJsonNull)
            assertEquals("warning", body.text("min_severity"))
            assertEquals(saved["event_types"], body["event_types"])
        }
    }

    @Test fun absentArchiveResultsLeaveTheReplyIntact() {
        for (input in listOf("{}", """{"archive_hits":null}""", """{"archive_hits":[]}""")) {
            assertTrue(JsonParser.parseString(input).asJsonObject.objects("archive_hits").isEmpty())
        }
    }
}
