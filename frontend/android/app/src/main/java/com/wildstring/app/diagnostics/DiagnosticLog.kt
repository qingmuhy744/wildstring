package com.wildstring.app.diagnostics

import android.os.Build
import android.os.SystemClock
import com.wildstring.app.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One process only. Callers supply fixed event names and state codes, never user content. */
internal object DiagnosticLog {
    private val buffer = DiagnosticBuffer(SystemClock::elapsedRealtime)
    val enabled = buffer.enabled
    val detailUntil = buffer.detailUntil

    fun enable(on: Boolean) = buffer.enable(on)
    fun detail(on: Boolean) = buffer.detail(on)
    fun clear() = buffer.clear()
    fun record(event: String, state: String) = buffer.record(event, state)
    fun report(): String {
        val events = buffer.snapshot()
        if (events.isEmpty()) return ""
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val format = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        return buildString {
            appendLine("WildString ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${BuildConfig.GIT_SHA.take(10)}")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine(SimpleDateFormat("yyyy-MM-dd Z", Locale.ROOT).format(Date(now)))
            for (entry in events) {
                append(format.format(Date(now - (elapsed - entry.time))))
                append("  ").append(entry.event).append(' ').appendLine(entry.state)
            }
        }.trimEnd()
    }
}

internal class DiagnosticBuffer(private val clock: () -> Long) {
    data class Entry(val time: Long, val event: String, val state: String)
    private val entries = ArrayDeque<Entry>()
    private val active = MutableStateFlow(false)
    private val until = MutableStateFlow(0L)
    val enabled = active.asStateFlow()
    val detailUntil = until.asStateFlow()

    @Synchronized fun enable(on: Boolean) {
        active.value = on
        if (on) record("diagnostics", "started")
        else {
            until.value = 0L
            clear()
        }
    }

    @Synchronized fun detail(on: Boolean) {
        if (!active.value) return
        until.value = if (on) clock() + 600_000L else 0L
        record("diagnostics", if (on) "detail_on" else "detail_off")
    }

    @Synchronized fun clear() = entries.clear()

    private fun prune(now: Long) {
        while (entries.isNotEmpty() && now - entries.first().time >= 300_000L) entries.removeFirst()
    }

    fun record(event: String, state: String) {
        if (!active.value) return
        synchronized(this) {
            if (!active.value) return
            val now = clock()
            prune(now)
            if (entries.size >= 500) entries.removeFirst()
            entries.addLast(Entry(now, event, state))
        }
    }

    @Synchronized fun snapshot(): List<Entry> {
        if (!active.value) return emptyList()
        prune(clock())
        return entries.toList()
    }
}
