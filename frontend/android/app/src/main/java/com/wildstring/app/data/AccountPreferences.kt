package com.wildstring.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.security.MessageDigest

/** Local preferences use the stable server/account identity, never a login generation. */
internal object AccountPreferences {
    @Synchronized fun forAccount(context: Context, legacyName: String, serverId: String?, userId: String?, keys: Set<String>): SharedPreferences {
        val identity = if (serverId != null && userId != null) "$serverId:$userId" else null
        val suffix = identity?.let { value -> MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) } } ?: "signed-out"
        val target = context.getSharedPreferences("$legacyName-account-$suffix", Context.MODE_PRIVATE)
        val legacy = context.getSharedPreferences(legacyName, Context.MODE_PRIVATE)
        if (identity != null && !legacy.contains("preferences_legacy_owner")) {
            target.edit {
                keys.forEach { key -> if (!target.contains(key)) when (val value = legacy.all[key]) {
                    is String -> putString(key, value)
                    is Int -> putInt(key, value)
                    is Boolean -> putBoolean(key, value)
                } }
            }
            legacy.edit { putString("preferences_legacy_owner", identity) }
        }
        return target
    }
}
