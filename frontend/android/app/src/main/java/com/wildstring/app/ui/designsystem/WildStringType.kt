package com.wildstring.app.ui.designsystem

import androidx.compose.ui.text.TextStyle

internal object WildStringType {
    fun numeric(style: TextStyle): TextStyle = style.copy(fontFeatureSettings = "tnum")
}

/** A transfer uses the total's unit for both numbers, including its first few bytes. */
internal fun formatBytes(bytes: Long, total: Long? = null): String {
    val scale = total ?: bytes
    val unit = when {
        scale < 1024 -> "B"
        scale < 1024 * 1024 -> "KB"
        scale < 1024 * 1024 * 1024 -> "MB"
        else -> "GB"
    }
    fun number(value: Long) = when (unit) {
        "B" -> value.toString()
        "KB" -> (value / 1024).toString()
        "MB" -> "%.1f".format(value / 1048576.0)
        else -> "%.1f".format(value / 1073741824.0)
    }
    return if (total == null) "${number(bytes)} $unit" else "${number(bytes)} / ${number(total)} $unit"
}
