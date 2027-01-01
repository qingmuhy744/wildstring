package com.wildstring.app.data

import com.google.gson.JsonObject
import com.wildstring.app.R

internal const val NOTIFICATION_TARGETS = "notification-targets"
internal const val NOTIFICATION_PREFERENCES = "notification-preferences"

internal enum class ChannelAction { Verify, Test, Disabled }

internal fun JsonObject.channelAction(): ChannelAction = when {
    text("kind") == "telegram" && !flag("verified") -> ChannelAction.Verify
    flag("verified") && flag("enabled") -> ChannelAction.Test
    else -> ChannelAction.Disabled
}

internal fun notificationErrorResource(code: String): Int? = when (code) {
    "notification_verification_not_required" -> R.string.push_error_verification_not_required
    "notification_target_disabled" -> R.string.push_error_disabled
    "notification_target_not_found" -> R.string.push_error_not_found
    "notification_target_not_verified", "telegram_verification_failed" -> R.string.agent_plat_err_verification_failed
    "notification_target_version_conflict" -> R.string.repo_content_changed
    "channel_timeout", "zhi_timeout", "webhook_timeout", "telegram_timeout" -> R.string.push_error_timeout
    "zhi_outcome_unknown", "webhook_outcome_unknown", "telegram_outcome_unknown" -> R.string.push_error_unknown
    "zhi_rate_limited", "webhook_rate_limited", "telegram_rate_limited" -> R.string.push_error_rate_limited
    "zhi_rejected", "webhook_rejected", "telegram_rejected" -> R.string.push_error_rejected
    else -> null
}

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
