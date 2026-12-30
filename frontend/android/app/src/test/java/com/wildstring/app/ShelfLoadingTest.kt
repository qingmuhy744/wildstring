package com.wildstring.app

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.wildstring.app.data.Account
import com.wildstring.app.ui.BookshelfScreen
import com.wildstring.app.ui.MusicViewModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37],
    application = Application::class,
    instrumentedPackages = ["com.wildstring.app.data.SessionStore", "com.wildstring.app.playback.AudioCache"],
    shadows = [BookPlaybackSyncConflictTest.MemorySessionKey::class],
)
class ShelfLoadingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val visible = mutableStateOf(false)
    private val response = CountDownLatch(1)
    @Volatile private var hold = false
    private val library = ScreenLibrary { path ->
        if (path == "book-libraries" && hold) check(response.await(15, TimeUnit.SECONDS))
    }
    private lateinit var vm: MusicViewModel
    private val firstBook get() = compose.onNodeWithTag("book-card-${library.books.first().id}")
    private val skeleton get() = compose.onNodeWithTag("books-skeleton")

    @Before fun setUp() {
        vm = compose.runOnUiThread { library.createViewModel(compose.activity) }
        compose.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val state = vm.state.value
            state.librariesSupported && !state.loading && state.sharing.data != null
        }
        compose.setContent {
            if (visible.value) BookshelfScreen({}, { _, _ -> }, foreground = true, vm = vm)
        }
    }

    @After fun unblock() = response.countDown()

    private fun openWhileLoading() {
        hold = true
        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            visible.value = true
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("books-filters").assertIsDisplayed()
    }

    private fun awaitBook() {
        compose.mainClock.autoAdvance = true
        compose.waitUntil(15_000) { firstBook.isDisplayed() }
    }

    @Test fun fastResponseSkipsSkeleton() {
        openWhileLoading()
        repeat(4) {
            skeleton.assertDoesNotExist()
            compose.mainClock.advanceTimeByFrame()
        }
        response.countDown()
        compose.waitUntil(15_000) {
            skeleton.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(1, ignoreFrameDuration = true)
            firstBook.isDisplayed()
        }
    }

    @Test fun slowResponseShowsSkeletonOnlyAfterDelay() {
        openWhileLoading()
        compose.mainClock.advanceTimeBy(144)
        skeleton.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(32)
        skeleton.assertIsDisplayed()
        response.countDown()
        awaitBook()
        skeleton.assertDoesNotExist()
    }

    @Test fun returningShowsBooksOnFirstFrameEvenDuringSlowRefresh() {
        compose.runOnUiThread { visible.value = true }
        awaitBook()
        compose.runOnUiThread { visible.value = false }
        firstBook.assertDoesNotExist()
        openWhileLoading()
        firstBook.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(320)
        firstBook.assertIsDisplayed()
        skeleton.assertDoesNotExist()
    }

    @Test fun anotherAccountCannotSeePreviousShelf() {
        compose.runOnUiThread { visible.value = true }
        awaitBook()
        compose.runOnUiThread { visible.value = false }
        firstBook.assertDoesNotExist()
        compose.runOnUiThread { vm.repository.session.bindAccount(Account("other", "另一个账号")) }
        openWhileLoading()
        firstBook.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(320)
        skeleton.assertIsDisplayed()
        firstBook.assertDoesNotExist()
    }

    @Test fun hidingLibraryDropsItsBooksBeforeReloadFinishes() {
        compose.runOnUiThread { visible.value = true }
        awaitBook()
        hold = true
        library.bookLibrary = library.bookLibrary.copy(displayed = false)
        val refresh = compose.runOnUiThread { vm.refreshSharing() }
        compose.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            refresh.isCompleted
        }
        firstBook.assertDoesNotExist()
        response.countDown()
        compose.waitUntil(15_000) { compose.onNodeWithText(AppLanguage.string(R.string.books_empty)).isDisplayed() }
    }
}
