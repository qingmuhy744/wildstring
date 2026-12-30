package com.wildstring.app

import android.app.Application
import android.content.ComponentName
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import com.github.takahirom.roborazzi.captureRoboImage
import com.wildstring.app.data.*
import com.wildstring.app.playback.*
import com.wildstring.app.ui.MusicState
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.ui.QueueRow
import com.wildstring.app.ui.WildStringApp
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37],
    application = Application::class,
    instrumentedPackages = ["com.wildstring.app.data.SessionStore", "com.wildstring.app.playback.AudioCache"],
    shadows = [BookPlaybackSyncConflictTest.MemorySessionKey::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WildStringScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test @Config(qualifiers = "zh-rCN-w432dp-h768dp-port-400dpi")
    fun phone() = screens("phone")

    @Test @Config(qualifiers = "zh-rCN-w1280dp-h800dp-land-xhdpi")
    fun pad() = screens("pad")

    private fun screens(device: String) {
        val library = ScreenLibrary()
        val vm = compose.runOnUiThread {
            val activity = compose.activity
            activity.enableEdgeToEdge()
            val context = activity.application
            AppLanguage.install(context)
            shadowOf(context).declareComponentUnbindable(ComponentName(context, PlaybackService::class.java))
            val session = SessionStore(context).apply {
                configure("https://screens.invalid/", false)
                write("wildstring_session=synthetic; Path=/; Max-Age=3600")
                bindAccount(library.account)
            }
            val settings = AppSettings(context)
            val cache = ClientCache(context, session, settings)
            val client = library.client
            val database = Room.inMemoryDatabaseBuilder(context, QueueDatabase::class.java).build()
            val downloads = OfflineDownloads(context, session, client)
            val repo = Repository(context, session, client, database, cache, settings, downloads)
            val images = library.images(context)
            // A paused UI never reads audio. Avoid opening Media3's separate on-disk cache and database.
            val audioCache = Shadow.newInstanceOf(AudioCache::class.java)
            val factory = viewModelFactory {
                initializer {
                    MusicViewModel(
                        repo, images, settings, CastSessionBinding(), PlaybackSharing(context, repo),
                        PodcastProgress(context, repo), SleepTimer(), audioCache,
                        PlaybackHealth(), PlaybackResolver(session, client, cache, downloads), context,
                    ).apply {
                        // The Compose rule destroys the activity and clears this ViewModel after each test.
                        addCloseable {
                            images.shutdown()
                            database.close()
                        }
                    }
                }
            }
            ViewModelProvider(activity, factory)[MusicViewModel::class.java]
        }
        compose.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val state = vm.state.value
            state.home != null && state.librariesSupported && !state.loading && state.sharing.data != null
        }
        compose.runOnUiThread {
            vm.settings.interfaceAnimations(false)
            // There is no Media3 service in the JVM. Supply its paused queue and keep the playhead fixed.
            val state = ReflectionHelpers.getField<MutableStateFlow<MusicState>>(vm, "mutable")
            val track = library.tracks.first()
            val queue = library.tracks.mapIndexed { index, item -> QueueRow(item.id, item.id, item.title, item.artist, index) }
            state.value = state.value.copy(
                current = track, duration = track.durationMs, entryId = track.id, queue = queue, mutationMessage = null,
            )
            vm.seek(library.home.positionMs)
        }
        compose.setContent { WildStringApp(vm) }

        // Act through accessibility so a platform press ripple cannot outlive the test clock.
        fun open(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)

        fun capture(screen: String, ready: SemanticsMatcher) {
            compose.waitUntil(15_000) { compose.onAllNodes(ready, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            for (theme in listOf("light", "dark")) {
                compose.runOnIdle { vm.settings.appearance(theme) }
                compose.onNodeWithTag("appearance-$theme").assertIsDisplayed()
                // Material navigation icons animate their tint across selection and theme changes.
                compose.mainClock.advanceTimeBy(512L)
                compose.waitForIdle()
                compose.onRoot().captureRoboImage("src/test/snapshots/$device-$theme-$screen.png")
            }
        }

        compose.onNodeWithTag(if (device == "pad") "navigation-rail" else "bottom-navigation").assertIsDisplayed()
        capture("home", hasTestTag("home-daily-${library.tracks.first().id}"))
        open("nav-library")
        capture("music", hasTestTag("alphabet-rail"))
        open("nav-books")
        val card = "book-card-${library.books.first().id}"
        capture("bookshelf", hasTestTag(card))
        open(card)
        // The directory and its reading history load independently.
        capture("book-detail", hasText(AppLanguage.string(R.string.chapter_unread)))
        open("nav-podcast")
        compose.waitUntil(15_000) { compose.runOnIdle {
            vm.podcastBrowser.state.value.listLoaded && vm.podcastCloud.value.preferences != null
        } }
        val show = "podcast-show-${library.shows.first().id}"
        if (device == "pad") open(show)
        capture("podcast", hasTestTag(if (device == "pad") "podcast-episode-${library.episodes.first().id}" else show))
        open("nav-mine")
        capture("mine", hasText(library.playlists.first().name))
        open("mini-player-open")
        capture("player", hasTestTag("artwork-atmosphere"))
    }
}
