package com.wildstring.app.diagnostics

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun FrameDiagnostics(window: Window) {
    val until by DiagnosticLog.detailUntil.collectAsStateWithLifecycle()
    if (until == 0L) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(until, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay((until - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            if (until == DiagnosticLog.detailUntil.value) DiagnosticLog.detail(false)
        }
    }
    DisposableEffect(window, until) {
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000
            if (duration >= 50 && SystemClock.elapsedRealtime() < until) {
                DiagnosticLog.record("ui.slow_frame", "${duration}ms")
            }
        }
        window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
        onDispose { window.removeOnFrameMetricsAvailableListener(listener) }
    }
}
