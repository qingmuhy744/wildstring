package com.wildstring.app

import com.wildstring.app.data.AuthStatus
import com.wildstring.app.data.networkGson
import org.junit.Assert.*
import org.junit.Test

class AuthBuildTest {
    @Test fun oldAndNewStatusResponsesRemainCompatible() {
        val gson = networkGson()
        val old = gson.fromJson("""{"configured":true,"authenticated":true,"version":"0.9.0"}""", AuthStatus::class.java)
        assertEquals("0.9.0", old.version)
        assertNull(old.build)
        val current = gson.fromJson("""{"configured":true,"authenticated":true,"version":"0.9.0","build":{"build_number":943,"commit_sha":"0123456789abcdef0123456789abcdef01234567","commit_time":"2026-11-07T02:00:00Z","dirty":true}}""", AuthStatus::class.java)
        assertEquals(943, current.build?.buildNumber)
        assertEquals("0123456789abcdef0123456789abcdef01234567", current.build?.commitSha)
        assertEquals("2026-11-07T02:00:00Z", current.build?.commitTime)
        assertEquals(true, current.build?.dirty)
        val partial = gson.fromJson("""{"configured":true,"authenticated":true,"build":{}}""", AuthStatus::class.java)
        assertNull(partial.build?.buildNumber)
        assertNull(partial.build?.dirty)
    }
}
