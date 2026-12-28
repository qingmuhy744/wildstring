package com.wildstring.app

import com.wildstring.app.data.*
import com.wildstring.app.ui.PodcastQueueWork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Local queue / auto-continue behavior from contracts/podcast-queue.md §2 and §5. */
class PodcastQueueTest {
    @Test fun queuedWorkIsCanceledAcrossAccountAndGenerationChanges() = runBlocking<Unit> {
        var owner = "old"
        var writes = 0
        val work = PodcastQueueWork(this) { owner }
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val old = work.launch {
            entered.complete(Unit)
            resume.await()
            work.check()
            writes += 1
        }
        entered.await()
        owner = "new"
        resume.complete(Unit)
        old.join()
        assertTrue(old.isCancelled)
        assertEquals(0, writes)

        val waiting = CompletableDeferred<Unit>()
        val sameOwner = work.launch { waiting.complete(Unit); CompletableDeferred<Unit>().await() }
        waiting.await()
        work.reset()
        sameOwner.join()
        assertTrue(sameOwner.isCancelled)
        work.launch { writes += 1 }.join()
        assertEquals(1, writes)
        work.reset()
        // Reset leaves an idle child scope for the controller; end the test's parent separately.
        coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
    }

    private fun episode(id: String, podcastId: String = "show", pubDate: String = "", completed: Boolean = false) =
        PodcastEpisode(id = id, podcastId = podcastId, guid = id, title = "Episode $id",
            audioUrl = "https://example.test/$id.mp3", pubDate = pubDate, completed = completed)

    private fun detail(vararg episodes: PodcastEpisode) =
        PodcastDetail(PodcastSummary(id = "show", title = "Show", feedUrl = "https://example.test/feed.xml"), episodes.toList())

    @Test fun playNextSkipsTheLoadedEpisodeAndOtherwiseInsertsAtTheFront() {
        val items = listOf(PodcastQueueItem("now", "manual"), PodcastQueueItem("later", "rule"))
        val skipped = podcastQueueEnqueue(items, "now", next = true, afterEpisodeId = "now", currentEpisodeId = "now")
        assertEquals(0, skipped.added)
        assertEquals(listOf("now", "later"), skipped.items.map { it.episodeId })
        val front = podcastQueueEnqueue(items, "fresh", next = true, afterEpisodeId = "elsewhere", currentEpisodeId = "elsewhere")
        assertEquals(listOf("fresh", "now", "later"), front.items.map { it.episodeId })
        assertEquals("manual", front.items.first().origin)
    }

    @Test fun appendPutsTheCurrentEpisodeAtTheTail() {
        val items = listOf(PodcastQueueItem("now", "manual"), PodcastQueueItem("later", "rule"))
        val appended = podcastQueueEnqueue(items, "fresh", next = false, currentEpisodeId = "fresh")
        assertEquals(listOf("now", "later", "fresh"), appended.items.map { it.episodeId })
        val again = podcastQueueEnqueue(appended.items, "now", next = false, currentEpisodeId = "now")
        assertEquals(0, again.added)
        assertEquals(listOf("now", "later", "fresh"), again.items.map { it.episodeId })
    }

    @Test fun nextEpisodeFollowsTheListAndSkipsCompletedByDefault() {
        val e1 = episode("1", pubDate = "2024-01-01T00:00:00Z")
        val e2 = episode("2", pubDate = "2024-02-01T00:00:00Z", completed = true)
        val e3 = episode("3", pubDate = "2024-03-01T00:00:00Z")
        assertEquals(e3, nextEpisode(e1, detail(e1, e2, e3)))
    }

    @Test fun completionReportedThroughProgressIsAlsoSkipped() {
        val e1 = episode("1"); val e2 = episode("2"); val e3 = episode("3")
        val progress = mapOf("2" to EpisodeProgress("2", completed = true))
        assertEquals(e3, nextEpisode(e1, detail(e1, e2, e3), progress))
        assertEquals(e2, nextEpisode(e1, detail(e1, e2, e3), preference = PodcastContinuePreference(skipCompleted = false)))
    }

    @Test fun autoContinueCanBeDisabledByPreference() {
        val e1 = episode("1"); val e2 = episode("2")
        assertNull(nextEpisode(e1, detail(e1, e2), preference = PodcastContinuePreference(autoContinue = false)))
        assertNull(nextEpisode(e1, detail(e1, e2), preference = PodcastContinuePreference(order = PodcastContinueOrder.OFF)))
        assertEquals(PodcastContinueOrder.FOLLOW, PodcastContinueOrder.fromStored(null))
        assertEquals(PodcastContinueOrder.NEWEST_FIRST, PodcastContinueOrder.fromStored("newest"))
    }

    @Test fun oldestAndNewestOrdersFollowPublishDates() {
        val e1 = episode("1", pubDate = "2024-01-01T00:00:00Z")
        val e2 = episode("2", pubDate = "2024-02-01T00:00:00Z")
        val e3 = episode("3", pubDate = "2024-03-01T00:00:00Z")
        val scrambled = detail(e3, e1, e2)
        assertEquals(e2, nextEpisode(e1, scrambled, preference = PodcastContinuePreference(order = PodcastContinueOrder.OLDEST_FIRST)))
        assertEquals(e2, nextEpisode(e3, scrambled, preference = PodcastContinuePreference(order = PodcastContinueOrder.NEWEST_FIRST)))
    }

    @Test fun nextEpisodeNeverCrossesShows() {
        val e1 = episode("1")
        val other = episode("2", podcastId = "other-show")
        assertNull(nextEpisode(e1, detail(e1, other)))
        assertNull(nextEpisode(e1, PodcastDetail(PodcastSummary(id = "other-show", title = "Other", feedUrl = "x"), listOf(e1, other))))
    }

    @Test fun onDemandKeepsExistingOriginAndMarksNewEntriesManual() {
        val items = listOf(PodcastQueueItem("a", "rule"), PodcastQueueItem("b", "manual"))
        val moved = podcastQueuePlace(items, "b", 0).items
        assertEquals(listOf("b", "a"), moved.map { it.episodeId })
        assertEquals("manual", moved.first().origin)
        val inserted = podcastQueuePlace(items, "c", 0)
        assertEquals(1, inserted.added)
        assertEquals(listOf("c", "a", "b"), inserted.items.map { it.episodeId })
        assertEquals("manual", inserted.items.first().origin)
        assertEquals("rule", inserted.items[1].origin)
    }

    @Test fun queueLimitDoesNotDropExistingEntries() {
        val items = List(PODCAST_QUEUE_LIMIT) { PodcastQueueItem("ep-$it", "manual") }
        val placed = podcastQueuePlace(items, "extra", 0)
        assertTrue(placed.atLimit)
        assertEquals(0, placed.added)
        assertEquals(PODCAST_QUEUE_LIMIT, placed.items.size)
        assertFalse(placed.items.any { it.episodeId == "extra" })
    }

    @Test fun removingPlayedEpisodePreservesNextOrigin() {
        val left = podcastQueueRemoveEpisode(listOf(PodcastQueueItem("done", "manual"), PodcastQueueItem("next", "rule")), "done")
        assertEquals(listOf("next"), left.map { it.episodeId })
        assertEquals("rule", left.single().origin)
    }

    @Test fun conflictKeepsLocalUntilTheUserChooses() {
        val local = listOf(PodcastQueueItem("local", "manual"))
        val server = listOf(PodcastQueueItem("server", "rule"))
        val kept = resolvePodcastQueueConflict(local, 4, server, PodcastQueueConflictChoice.KEEP_LOCAL)
        assertEquals(local, kept.items)
        assertFalse(kept.upload)
        val overwrite = resolvePodcastQueueConflict(local, 4, server, PodcastQueueConflictChoice.OVERWRITE)
        assertEquals(4, overwrite.version)
        assertEquals(local, overwrite.items)
        assertTrue(overwrite.upload)
        val take = resolvePodcastQueueConflict(local, 4, server, PodcastQueueConflictChoice.USE_SERVER)
        assertEquals(server, take.items)
        assertFalse(take.upload)
    }

    @Test fun updatingOneShowKeepsTheOthersAndDefaultAutoContinue() {
        val current = PodcastQueuePreferences(
            defaultAction = "queue_last",
            autoLimit = 3,
            autoContinue = false,
            shows = mapOf(
                "a" to PodcastShowQueuePreference(action = "ignore", autoLimit = 1),
                "b" to PodcastShowQueuePreference(action = "queue_last", autoLimit = 2, autoContinue = false),
            ),
        )
        val next = podcastPreferencesUpdatingShow(current, "b", current.shows.orEmpty().getValue("b").copy(action = "queue_next", autoLimit = 4))
        assertEquals("ignore", next.shows.orEmpty().getValue("a").action)
        assertEquals("queue_next", next.shows.orEmpty().getValue("b").action)
        assertEquals(4, next.shows.orEmpty().getValue("b").autoLimit)
        assertFalse(next.autoContinue)
        assertEquals("queue_last", next.defaultAction)
    }

    @Test fun defaultAutoContinueFollowsMatchingShowsOnly() {
        val current = PodcastQueuePreferences(
            autoContinue = true,
            shows = mapOf(
                "follow" to PodcastShowQueuePreference(autoContinue = true, action = "queue_last"),
                "override" to PodcastShowQueuePreference(autoContinue = false, action = "ignore"),
            ),
        )
        val next = podcastPreferencesUpdatingAutoContinue(current, false)
        assertFalse(next.autoContinue)
        assertFalse(next.shows.orEmpty().getValue("follow").autoContinue)
        assertEquals("queue_last", next.shows.orEmpty().getValue("follow").action)
        assertFalse(next.shows.orEmpty().getValue("override").autoContinue)
        assertEquals("ignore", next.shows.orEmpty().getValue("override").action)
    }

    @Test fun apiOrderUsesAscDesc() {
        assertEquals("asc", PodcastContinueOrder.OLDEST_FIRST.toQueueApi())
        assertEquals("desc", PodcastContinueOrder.NEWEST_FIRST.toQueueApi())
        assertEquals("follow", PodcastContinueOrder.FOLLOW.toQueueApi())
        assertEquals("off", PodcastContinueOrder.OFF.toQueueApi())
        assertEquals(PodcastContinueOrder.OLDEST_FIRST, podcastContinueOrderFromApi("asc"))
        assertEquals(PodcastContinueOrder.NEWEST_FIRST, podcastContinueOrderFromApi("desc"))
        assertEquals(PodcastContinueOrder.OFF, podcastContinueOrderFromApi("off"))
        assertEquals(PodcastContinueOrder.FOLLOW, podcastContinueOrderFromApi("follow"))
    }

    @Test fun showAutoContinueOverridesTheAccountDefault() {
        val prefs = PodcastQueuePreferences(
            autoContinue = true,
            shows = mapOf("show" to PodcastShowQueuePreference(autoContinue = false, order = "asc", skipCompleted = false)),
        )
        val cached = PodcastContinuePreference(autoContinue = true)
        val show = podcastContinuePreferenceFor(prefs, "show", cached)
        assertFalse(show.autoContinue)
        assertEquals(PodcastContinueOrder.OLDEST_FIRST, show.order)
        assertFalse(show.skipCompleted)
        assertTrue(podcastContinuePreferenceFor(prefs, "other", cached).autoContinue)
        assertFalse(podcastContinuePreferenceFor(null, "show", cached.copy(autoContinue = false)).autoContinue)
    }

    @Test fun showLineupStaysOnTheShowAndManualNextWorksWhenAutoContinueIsOff() {
        val e1 = episode("1")
        val e2 = episode("2")
        val e3 = episode("3", completed = true)
        val e4 = episode("4")
        val show = detail(e1, e2, e3, e4)
        val off = PodcastContinuePreference(autoContinue = false)
        assertEquals(listOf("1", "2"), podcastShowLineup(e2, show, off).map { it.id })
        assertEquals("4", podcastManualNeighbor(e2, show, off, offset = 1)?.id)
        assertEquals("1", podcastManualNeighbor(e2, show, off, offset = -1)?.id)
        assertNull(podcastManualNeighbor(e2, show, PodcastContinuePreference(order = PodcastContinueOrder.OFF), 1))
        assertEquals(listOf("1", "2", "4"), podcastShowLineup(e2, show).map { it.id })
    }

    @Test fun uploadNormalizesInboxAndBlankActions() {
        val uploaded = PodcastQueuePreferences(
            defaultAction = "inbox",
            autoLimit = 200,
            shows = mapOf(
                "blank" to PodcastShowQueuePreference(action = ""),
                "next" to PodcastShowQueuePreference(action = "queue_next"),
            ),
        ).forUpload()
        assertEquals("queue_last", uploaded.defaultAction)
        assertEquals(100, uploaded.autoLimit)
        assertEquals("queue_last", uploaded.shows.orEmpty().getValue("blank").action)
        assertEquals("queue_next", uploaded.shows.orEmpty().getValue("next").action)
    }

    @Test fun nullAddedAtFromGsonBecomesEmpty() {
        val json = """{"version":2,"items":[{"episode_id":"ep","origin":"rule","added_at":null},{"episode_id":"blank","origin":"manual","added_at":"  "}]}"""
        val snapshot = networkGson().fromJson(json, PodcastQueueSnapshot::class.java).normalized()
        assertEquals(listOf("", ""), snapshot.items.map { it.addedAt })
        assertEquals(listOf("rule", "manual"), snapshot.items.map { it.origin })
    }

    @Test fun syncFailureKeepsTheRequiredSentenceAndARetry() {
        val message = podcastSyncFailureMessage("无法连接服务器，请检查地址和网络。")
        assertTrue(message.contains(PODCAST_SYNC_FAILED))
        assertTrue(message.contains("可以重试"))
        assertTrue(message.contains("无法连接"))
    }

    @Test fun playNextInsertsAfterTheCurrentEpisodeWithoutStacking() {
        val items = listOf(PodcastQueueItem("now", "manual"), PodcastQueueItem("later", "rule"))
        val placed = podcastQueueEnqueue(items, "fresh", next = true, afterEpisodeId = "now")
        assertEquals(listOf("now", "fresh", "later"), placed.items.map { it.episodeId })
        assertEquals("manual", placed.items[1].origin)
        assertEquals("rule", placed.items[2].origin)
        val again = podcastQueueEnqueue(placed.items, "later", next = false)
        assertEquals(0, again.added)
        assertEquals(placed.items.map { it.episodeId }, again.items.map { it.episodeId })
    }

    @Test fun musicRepeatOrShuffleModesWouldBlockPodcastAdvance() {
        assertTrue(podcastAdvanceBlocked(repeatOne = true, repeatAll = false, shuffle = false))
        assertTrue(podcastAdvanceBlocked(repeatOne = false, repeatAll = true, shuffle = false))
        assertTrue(podcastAdvanceBlocked(repeatOne = false, repeatAll = false, shuffle = true))
        assertFalse(podcastAdvanceBlocked(repeatOne = false, repeatAll = false, shuffle = false))
    }

    @Test fun continuationUsesCurrentShowOrderAndSkipsCompletedEpisodes() {
        val showB = PodcastSummary(id = "show-b", title = "Show B", feedUrl = "https://example.test/b.xml")
        val b1 = episode("b1", podcastId = "show-b", pubDate = "2024-02-01T00:00:00Z")
        val b2 = episode("b2", podcastId = "show-b", pubDate = "2024-02-02T00:00:00Z", completed = true)
        val b3 = episode("b3", podcastId = "show-b", pubDate = "2024-02-03T00:00:00Z")
        val detailB = PodcastDetail(showB, listOf(b3, b2, b1))

        val prefs = PodcastQueuePreferences(
            autoContinue = false,
            shows = mapOf(
                "show-a" to PodcastShowQueuePreference(order = "follow", skipCompleted = true, autoContinue = true),
                "show-b" to PodcastShowQueuePreference(order = "asc", skipCompleted = true, autoContinue = true),
            ),
        )
        val cached = PodcastContinuePreference(autoContinue = false)

        val preference = podcastContinuePreferenceFor(prefs, "show-b", cached)
        assertEquals(b3, nextEpisode(b1, detailB, preference = preference))
        assertNull(nextEpisode(b3, detailB, preference = preference))
    }

    @Test fun effectiveShowPreferenceNormalizesDeliveryAction() {
        val prefs = PodcastQueuePreferences(
            autoContinue = true,
            shows = mapOf(
                "legacy-show" to PodcastShowQueuePreference(action = "inbox", autoLimit = 5),
                "next-show" to PodcastShowQueuePreference(action = "queue_next"),
            ),
        )
        val legacy = effectiveShowPreference(prefs, "legacy-show")
        assertEquals("queue_last", legacy.action)

        val next = effectiveShowPreference(prefs, "next-show")
        assertEquals("queue_next", next.action)

        val defaultPref = effectiveShowPreference(prefs, "unconfigured-show")
        assertEquals("queue_last", defaultPref.action)
    }

    @Test fun normalizeDeliveryActionAdversarialInputs() {
        val invalidInputs = listOf(
            "INBOX", "QUEUE_LAST", "QUEUE_NEXT", "IGNORE",
            "inbox", " inbox ", "  ", "\t\n", "undefined", "null",
            "random_string", "12345", "queue_first", "later",
        )
        for (input in invalidInputs) {
            assertEquals("Expected $input to normalize to queue_last", "queue_last", normalizeDeliveryAction(input))
        }
        assertEquals("queue_last", normalizeDeliveryAction(null))
        assertEquals("queue_last", normalizeDeliveryAction(""))
        assertEquals("queue_last", normalizeDeliveryAction("queue_last"))
        assertEquals("queue_next", normalizeDeliveryAction("queue_next"))
        assertEquals("ignore", normalizeDeliveryAction("ignore"))
    }

    @Test fun episodeFavoriteTruthTableExhaustive() {
        val cases = listOf(
            Triple(false, false, false),
            Triple(true, false, true),
            Triple(false, true, true),
            Triple(true, true, true),
        )
        for ((loved, favorite, expected) in cases) {
            val ep = episode("test").copy(loved = loved, favorite = favorite)
            assertEquals("isFavorite mismatch for loved=$loved, favorite=$favorite", expected, ep.isFavorite)
        }
    }

    @Test fun downloadQueueAcceptsFractionalProgress() {
        val json = """{"total_pending":1,"downloading":[{"episode_id":"e1","progress_pct":42.5}],"recent_completed":[{"episode_id":"e2","progress_pct":96.5}]}"""
        val info = com.google.gson.Gson().fromJson(json, PodcastDownloadQueueInfo::class.java)
        assertEquals(42.5, info.downloading.single().progressPct!!, 0.0)
        assertEquals(96.5, info.recentCompleted.single().progressPct!!, 0.0)
    }

    @Test fun queueWriteBodyOmitsBlankAddedAtEvenWithSerializeNulls() {
        val update = PodcastQueueUpdate(
            version = 3,
            deviceId = "android-phone",
            items = listOf(
                PodcastQueueWriteItem("fresh", "manual", null),
                PodcastQueueWriteItem("blank", "manual", "  "),
                PodcastQueueWriteItem("kept", "rule", "2026-11-10T08:00:00+00:00"),
            ),
        )
        val withTimestamps = networkGson().toJson(update.writeBody(includeAddedAt = true))
        assertFalse(withTimestamps.contains("null"))
        val parsed = com.google.gson.JsonParser.parseString(withTimestamps).asJsonObject
        val items = parsed.getAsJsonArray("items")
        assertFalse(items[0].asJsonObject.has("added_at"))
        assertFalse(items[1].asJsonObject.has("added_at"))
        assertEquals("2026-11-10T08:00:00+00:00", items[2].asJsonObject.get("added_at").asString)

        val legacy = networkGson().toJson(update.writeBody(includeAddedAt = false))
        assertFalse(legacy.contains("added_at"))
        assertFalse(legacy.contains("null"))
    }
}
