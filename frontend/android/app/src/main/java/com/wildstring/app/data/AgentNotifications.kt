package com.wildstring.app.data

import com.google.gson.JsonObject

internal const val NOTIFICATION_TARGETS = "notification-targets"
internal const val NOTIFICATION_PREFERENCES = "notification-preferences"

internal fun notificationTarget(kind: String, name: String, direct: Boolean, fields: Map<String, String>): JsonObject {
    val body = jsonBody("kind" to kind, "name" to name.trim(), "enabled" to (kind != "telegram"),
        "proxy_mode" to if (direct) "direct" else "inherit")
    val keys = when (kind) {
        "zhi" -> listOf("server_url", "target_key", "aes_key")
        "webhook" -> listOf("webhook_url", "secret", "bearer_token")
        "telegram" -> {
            fields["topic_id"]?.toLongOrNull()?.let { body.addProperty("topic_id", it) }
            listOf("bot_token", "chat_id")
        }
        else -> error("Unknown channel")
    }
    for (key in keys) fields[key]?.trim()?.takeIf(String::isNotEmpty)?.let { body.addProperty(key, it) }
    return body
}

internal data class NotificationSubscription(val enabled: Boolean, val severity: String, val events: Set<String>) {
    constructor(json: JsonObject) : this(
        json.flag("outbound_enabled"), json.text("min_severity", "info"),
        json.get("event_types")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }?.toSet().orEmpty(),
    )
}

private val clockTime = Regex("([01][0-9]|2[0-3]):[0-5][0-9]")

internal data class QuietHours(val start: String, val end: String, val timezone: String) {
    constructor(json: JsonObject) : this(
        json.text("quiet_start"), json.text("quiet_end"), json.text("timezone", java.util.TimeZone.getDefault().id),
    )
    val valid get() = timezone.isNotBlank() && ((start.isBlank() && end.isBlank()) ||
        (clockTime.matches(start) && clockTime.matches(end)))
}

internal fun notificationPreferences(subscription: NotificationSubscription, quiet: QuietHours) = jsonBody(
    "outbound_enabled" to subscription.enabled, "telegram_enabled" to subscription.enabled,
    "min_severity" to subscription.severity, "event_types" to jsonStrings(subscription.events.toList()),
    "quiet_start" to quiet.start.takeIf(String::isNotBlank), "quiet_end" to quiet.end.takeIf(String::isNotBlank),
    "timezone" to quiet.timezone.trim(),
)
