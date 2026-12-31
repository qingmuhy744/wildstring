package com.wildstring.app

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.ui.openArchiveHit
import okhttp3.mockwebserver.MockResponse
import org.junit.Rule
import org.junit.Test

class ArchivePlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun referencesUseEpisodeSecondsAndChapterRelativeOffsets() {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[MusicViewModel::class.java] }
        PodcastCastFixture().use { fixture ->
            fixture.speech = { request ->
                if (request.path == "/api/v1/books/cast_book") {
                    MockResponse().setHeader("Content-Type", "application/json").setBody(
                        """{"id":"cast_book","title":"林间来信","authors":["林晓"],"library_id":"library","has_audiobook":true}""")
                } else null
            }
            try {
                val login = compose.runOnIdle { vm.connect(fixture.address, "cast", "synthetic-password", true) }
                compose.waitUntil(20_000) { login.isCompleted && vm.state.value.connected && compose.runOnIdle { vm.controller != null } }
                compose.runOnIdle {
                    vm.settings.appearance(InstrumentationRegistry.getArguments().getString("auditTheme") ?: "light")
                    vm.openArchiveHit(JsonParser.parseString(
                        """{"kind":"podcast","episode_id":"episode-1","podcast_id":"studio","podcast_title":"声音档案","start_sec":5.25}"""
                    ).asJsonObject)
                }
                compose.waitUntil(10_000) {
                    compose.runOnIdle {
                        vm.state.value.current?.podcastEpisodeId == "episode-1" &&
                            vm.controller?.let { it.isPlaying && it.currentPosition in 5250..7499 } == true
                    }
                }
                compose.runOnIdle {
                    vm.openArchiveHit(JsonParser.parseString(
                        """{"kind":"note","format":"audiobook","book_id":"cast_book","chapter_index":1,"start_sec":1.125}"""
                    ).asJsonObject)
                }
                compose.waitUntil(10_000) {
                    val state = vm.bookPlayback.state.value
                    state.playing && state.index == 1 && vm.bookPlayback.positionMs.value in 1125..2999
                }
            } finally {
                compose.runOnIdle {
                    vm.controller?.pause()
                    vm.bookPlayback.stopAndClose()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }
}
