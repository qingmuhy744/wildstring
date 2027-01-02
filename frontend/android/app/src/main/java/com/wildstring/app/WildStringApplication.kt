package com.wildstring.app

import com.wildstring.app.diagnostics.DiagnosticLog

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.room.Room
import coil.ImageLoader
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import com.wildstring.app.data.*
import com.wildstring.app.diagnostics.CrashHandler
import com.wildstring.app.update.AppUpdater
import com.wildstring.app.ui.NarrationHost
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import okhttp3.OkHttpClient

@HiltAndroidApp
class WildStringApplication : Application() {
    internal val narration = NarrationHost(this)
    internal val updater by lazy { AppUpdater(this) }

    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate() {
        // Compose Foundation 1.12/1.13's BasicTextField size, height-in-lines, and min-size
        // modifier nodes read CompositionLocal / LayoutDirection in update() even while the layout
        // node is detached. When a page moves through movableContentOf (settings <-> catalog) or
        // SubcomposeLayout (Scaffold / BoxWithConstraints) in the same frame as a text style
        // change, attach throws, leaves half-attached modifier nodes, and the next Activity destroy
        // crashes with "Must run runDetachLifecycle() once after runAttachLifecycle()". Keep all
        // three paths on the legacy modifiers until upstream stops reading from detached nodes;
        // MovableTextFieldTest guards the regression.
        ComposeFoundationFlags.isBasicTextFieldMinSizeOptimizationEnabled = false
        ComposeFoundationFlags.isBasicTextFieldHeightInLinesOptimizationEnabled = false
        ComposeFoundationFlags.isBasicTextFieldSizeOptimizationEnabled = false
        super.onCreate()
        AppLanguage.install(this)
        CrashHandler.install(this)
        CrashHandler.captureUncapturedProcessExit(this)
        restoreClassicLauncher()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        trimReaderModels(level, narration.active, ::releaseIdleOnDeviceModels)
    }

    /** People who picked the removed red icon disabled ClassicIcon. Turn that entry back on first. */
    private fun restoreClassicLauncher() {
        val manager = packageManager
        val classic = ComponentName(this, "com.wildstring.app.ClassicIcon")
        val red = ComponentName(this, "com.wildstring.app.RedClothIcon")
        runCatching {
            manager.setComponentEnabledSetting(classic, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            manager.setComponentEnabledSetting(red, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        }
    }
}
internal fun trimReaderModels(level: Int, active: Boolean, release: (Boolean) -> Unit) {
    when (level) {
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> release(true)
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
        ComponentCallbacks2.TRIM_MEMORY_MODERATE -> if (!active) release(false)
    }
}

@Module @InstallIn(SingletonComponent::class)
object ApplicationModule {
    @Provides @Singleton fun client(session: SessionStore, cache: ClientCache): OkHttpClient = OkHttpClient.Builder()
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .addInterceptor(OriginGuard({ session.endpoint }, profile = session::cacheScope, unauthorized = {
            DiagnosticLog.record("session", "http_401")
            session.invalidate()
        }))
        .addInterceptor(ScopedSessionInterceptor(session::requestState, session::cookieFor, session::cookieFrom))
        .addInterceptor(CoverCacheInterceptor(cache, session))
        .addInterceptor(AgentTimeoutInterceptor())
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).cache(null).build()
    @Provides @Singleton fun database(@ApplicationContext context: Context): QueueDatabase =
        Room.databaseBuilder(context, QueueDatabase::class.java, "playback.db").addMigrations(QueueDatabase.MIGRATION_1_2, QueueDatabase.MIGRATION_2_3).build()
    @Provides @Singleton fun images(@ApplicationContext context: Context, client: OkHttpClient): ImageLoader =
        // A local server can be reachable without an Android INTERNET network; let HTTP and
        // our private cover cache decide instead of Coil forcing cache-only requests.
        ImageLoader.Builder(context).okHttpClient(client).networkObserverEnabled(false).diskCache(null).build()
}
