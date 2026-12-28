package com.wildstring.app

import com.wildstring.app.diagnostics.DiagnosticBuffer
import org.junit.Assert.*
import org.junit.Test

class DiagnosticBufferTest {
    @Test fun disabledNeverSamplesAndClosingDiscardsTheSession() {
        var reads = 0
        val log = DiagnosticBuffer { reads++.toLong() }
        log.record("reader.back", "system_exit")
        log.detail(true)
        assertEquals(0, reads)
        assertTrue(log.snapshot().isEmpty())
        log.enable(true)
        log.detail(true)
        assertTrue(log.detailUntil.value > 0L)
        log.record("reader.back", "system_exit")
        log.enable(false)
        assertEquals(0L, log.detailUntil.value)
        log.enable(true)
        assertEquals(listOf("started"), log.snapshot().map { it.state })
    }

    @Test fun boundedHistoryExpiresEvenWithoutMoreEvents() {
        var now = 0L
        val log = DiagnosticBuffer { now }
        log.enable(true)
        repeat(520) { log.record("test", it.toString()) }
        assertEquals("20", log.snapshot().first().state)
        now = 299_999
        log.record("reader.back", "system_exit")
        now++
        assertEquals("system_exit", log.snapshot().single().state)
        log.clear()
        assertTrue(log.snapshot().isEmpty())
        assertTrue(log.enabled.value)
    }
}
