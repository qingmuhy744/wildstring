package com.wildstring.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AlbumEditionsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun switchVersionAndEditActiveTrackInAlbumQueue() {
        AlbumFixture(role = "editor").use { fixture ->
            val single = fixture.tracks.single().copy(partNumber = 1)
            val alternate = single.copy(id = "live", version = "现场版", durationMs = 157000)
            val primary = single.copy(version = "纯享版", alternates = listOf(alternate))
            val next = single.copy(id = "next", title = "向海而行", partNumber = 2, version = "录音室版")
            fixture.tracks = listOf(primary, next)
            val writes = CopyOnWriteArrayList<JsonObject>()
            val metadata = JsonParser.parseString("""{"track_id":"live","version":3,"observed":{},
                "effective":{"title":"山谷回声","artists":["南风乐团"],"album":"山海之间",
                "track_number":1,"part_number":1,"version":"现场版"},
                "overrides":{"tags":["夏天"],"album_artists":["AC/DC"]}}""").asJsonObject
            fixture.handler = { request ->
                val url = request.requestUrl!!
                if (url.encodedPath == "/api/v1/manage/tracks/live/metadata" && url.queryParameter("library_id") == "music-one") {
                    if (request.method == "PUT") {
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        writes += body
                        metadata.addProperty("version", body["version"].asInt + 1)
                        metadata.add("overrides", body["overrides"])
                        body["overrides"].asJsonObject.entrySet().forEach { (key, value) ->
                            metadata["effective"].asJsonObject.add(key, value)
                        }
                    }
                    fixture.json(metadata)
                } else null
            }
            val vm = fixture.open(compose)
            try {
                compose.onNodeWithText("01.1", useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithTag("track-edition-1", useUnmergedTree = true).assertHasNoClickAction()
                val switcher = compose.onNodeWithTag("track-edition-0")
                    .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                auditShot("album-editions", settle = true)
                switcher.performClick()
                compose.onNodeWithTag("edition-option-${primary.id}").assertIsSelected()
                    .assert(hasText("00:12"))
                compose.onNodeWithTag("edition-option-live").assertIsNotSelected()
                    .assert(hasText("02:37"))
                auditShot("album-edition-menu", settle = true)
                compose.onNodeWithTag("edition-option-live").performClick()
                compose.waitUntil(10_000) {
                    vm.state.value.current?.id == "live" && vm.state.value.playing &&
                        vm.state.value.queue.map { it.trackId } == listOf("live", "next")
                }
                compose.runOnIdle { vm.controller?.pause() }
                assertTrue("/api/v1/tracks/live/stream" in fixture.paths)
                assertEquals("live", vm.state.value.tracks.first().id)
                switcher.assert(hasText("现场版"))
                auditShot("album-edition-active", settle = true)
                compose.onNodeWithTag("track-action-0").performClick()
                compose.onNodeWithTag("song-action-${uiString(R.string.track_split_title)}").assertDoesNotExist()
                compose.onNodeWithTag("song-action-${uiString(R.string.track_edit)}").performScrollTo().performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("metadata-version").fetchSemanticsNodes().isNotEmpty() }
                val version = compose.onNodeWithTag("metadata-version")
                val part = compose.onNodeWithTag("metadata-part_number")
                val save = compose.onNodeWithText(uiString(R.string.lib_mgmt_save_changes))
                part.performScrollTo().assert(hasText("1"))
                version.assert(hasText("现场版"))
                auditShot("album-edition-editor", settle = true)
                part.performTextReplacement("1000")
                save.assertIsNotEnabled()
                compose.onNodeWithText(uiString(R.string.lib_mgmt_part_range)).assertExists()
                part.performTextReplacement("2")
                version.performScrollTo().performTextReplacement("音乐会版")
                save.assertIsEnabled().performClick()
                compose.waitUntil(10_000) { writes.size == 1 && compose.onAllNodesWithText(
                    uiString(R.string.lib_mgmt_metadata_saved)).fetchSemanticsNodes().isNotEmpty() }
                val sent = writes.single()["overrides"].asJsonObject
                assertEquals(3, writes.single()["version"].asInt)
                assertEquals("音乐会版", sent["version"].asString)
                assertEquals(2, sent["part_number"].asInt)
                assertEquals("夏天", sent["tags"].asJsonArray.single().asString)
                assertEquals("AC/DC", sent["album_artists"].asJsonArray.single().asString)
                version.performScrollTo().performTextClearance()
                part.performScrollTo().performTextClearance()
                save.assertIsEnabled().performClick()
                compose.waitUntil(10_000) { writes.size == 2 }
                val cleared = writes.last()["overrides"].asJsonObject
                assertEquals(4, writes.last()["version"].asInt)
                assertTrue(cleared["version"].isJsonNull)
                assertTrue(cleared["part_number"].isJsonNull)
                assertEquals(sent["tags"], cleared["tags"])
                assertFalse("/api/v1/manage/tracks/${primary.id}/metadata" in fixture.paths)
            } finally {
                compose.runOnIdle {
                    vm.controller?.stop()
                    vm.settings.appearance("system")
                    vm.repository.session.invalidate()
                }
            }
        }
    }
}
