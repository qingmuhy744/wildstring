package com.wildstring.app.cast

import com.google.gson.Gson
import com.wildstring.app.data.CastPlaybackState
import com.wildstring.app.data.CastSnapshot
import com.wildstring.app.data.Repository
import com.wildstring.app.data.RequestOwner
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request

class BridgeEventStream(
    private val repository: Repository,
    private val scope: CoroutineScope,
    private val onCastDevices: (CastSnapshot) -> Unit,
    private val onCastState: (CastPlaybackState) -> Unit,
    private val onConnectionChange: (Boolean) -> Unit,
    private val onPlaybackChanged: () -> Unit,
    private val refreshSnapshot: suspend () -> Unit,
) {
    private val gson = Gson()
    // Apply playback reports on the coordinator's dispatcher in stream order.
    private val playbackContext = scope.coroutineContext.minusKey(Job)
    private val sseClient = repository.client.newBuilder()
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    private var job: Job? = null
    @Volatile private var activeCall: Call? = null
    private var boundScopeKey: String? = null

    fun startIfNeeded() {
        val owner = repository.session.cacheScope() ?: return
        val endpoint = repository.session.endpoint?.toString().orEmpty()
        val key = "$owner@$endpoint"
        if (job?.isActive == true && boundScopeKey == key) return
        stop()
        boundScopeKey = key
        job = scope.launch(Dispatchers.IO) {
            withContext(playbackContext) { refreshSnapshot() }
            var backoffMs = 1_000L
            var reconnecting = false
            while (isActive) {
                val connected = runCatching {
                    val activeOwner = repository.session.cacheScope()
                    if (activeOwner != owner) return@launch
                    val url = repository.url("api", "v1", "events")
                    val req = Request.Builder()
                        .url(url)
                        .header("Accept", "text/event-stream")
                        .header("Cache-Control", "no-cache")
                        .tag(RequestOwner::class.java, RequestOwner(activeOwner))
                        .get()
                        .build()
                    val call = sseClient.newCall(req)
                    activeCall = call
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            onConnectionChange(false)
                            return@use false
                        }
                        onConnectionChange(true)
                        if (reconnecting) onPlaybackChanged()
                        withContext(playbackContext) { refreshSnapshot() }
                        backoffMs = 1_000L
                        val stream = resp.body.byteStream()
                        val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
                        var eventName = "message"
                        val dataLines = ArrayList<String>()
                        while (isActive) {
                            val line = reader.readLine() ?: break
                            when {
                                line.isEmpty() -> {
                                    if (dataLines.isNotEmpty()) {
                                        dispatchEvent(eventName, dataLines.joinToString("\n"))
                                        dataLines.clear()
                                    }
                                    eventName = "message"
                                }
                                line.startsWith(":") -> Unit
                                line.startsWith("event:") -> {
                                    eventName = line.removePrefix("event:").trim()
                                }
                                line.startsWith("data:") -> {
                                    dataLines.add(line.removePrefix("data:").trimStart())
                                }
                            }
                        }
                        true
                    }
                }.getOrElse { err ->
                    if (err is CancellationException) throw err
                    onConnectionChange(false)
                    false
                }
                activeCall = null
                if (!isActive) break
                onConnectionChange(false)
                reconnecting = true
                delay(if (connected) 1_000L else backoffMs)
                if (!connected) {
                    backoffMs = (backoffMs * 2L).coerceAtMost(15_000L)
                }
            }
        }
    }

    fun stop() {
        boundScopeKey = null
        runCatching { activeCall?.cancel() }
        activeCall = null
        job?.cancel()
        job = null
        onConnectionChange(false)
    }

    private suspend fun dispatchEvent(event: String, payload: String) {
        when (event) {
            "playback.changed" -> onPlaybackChanged()
            "cast.devices" -> runCatching { gson.fromJson(payload, CastSnapshot::class.java) }
                .getOrNull()
                ?.let { withContext(playbackContext) { onCastDevices(it) } }
            "cast.state" -> runCatching { gson.fromJson(payload, CastPlaybackState::class.java) }
                .getOrNull()
                ?.let { withContext(playbackContext) { onCastState(it) } }
        }
    }
}
