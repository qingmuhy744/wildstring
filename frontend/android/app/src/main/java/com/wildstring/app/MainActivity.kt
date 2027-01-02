package com.wildstring.app

import com.wildstring.app.diagnostics.DiagnosticLog

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import com.wildstring.app.diagnostics.CrashHandler
import com.wildstring.app.ui.CrashRecoveryScreen
import com.wildstring.app.ui.MusicViewModel
import com.wildstring.app.ui.WildStringApp
import com.wildstring.app.ui.AndroidLayoutMode
import com.wildstring.app.ui.androidLayoutMode
import com.wildstring.app.ui.applySystemBarAppearance

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val model: MusicViewModel by viewModels()
    internal var readerImmersive by mutableStateOf(false)
    internal var onBookFind: (() -> Unit)? = null
    internal var onFind: (() -> Unit)? = null
    internal var onTogglePlayback: (() -> Unit)? = null

    // Focused controls receive keys first, including Space to activate a Compose button.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event.repeatCount == 0) DiagnosticLog.record("navigation", "back_key_down")
        if (currentFocus?.onCheckIsTextEditor() == true) return super.onKeyDown(keyCode, event)
        val action = when {
            event.hasModifiers(KeyEvent.META_CTRL_ON) -> when (keyCode) {
                KeyEvent.KEYCODE_F -> onBookFind ?: onFind
                KeyEvent.KEYCODE_P -> onTogglePlayback
                else -> null
            }
            event.hasNoModifiers() && keyCode == KeyEvent.KEYCODE_SPACE -> onTogglePlayback
            event.hasNoModifiers() && keyCode == KeyEvent.KEYCODE_ESCAPE &&
                onBackPressedDispatcher.hasEnabledCallbacks() -> onBackPressedDispatcher::onBackPressed
            else -> null
        } ?: return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) action()
        return true
    }

    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(AppLanguage.wrap(newBase)) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleExternalEbookIntent(intent)
        com.wildstring.app.update.AppUpdater.get(this).checkAutomatically()
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        window.applySystemBarAppearance(
            dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES,
        )
        setContent {
            val preferences by model.settings.state.collectAsStateWithLifecycle()
            val playerLandscape by model.playerLandscape.collectAsStateWithLifecycle()
            val configuration = LocalConfiguration.current
            LaunchedEffect(preferences.orientation, playerLandscape, configuration) {
                requestedOrientation = if (playerLandscape) ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE else when (preferences.orientation) {
                    "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    "sensor" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
                    else -> {
                        // A portrait lock can letterbox a newly unfolded display. Use its full bounds
                        // to release the lock, and keep using the actual window for layout.
                        val mode = if (Build.VERSION.SDK_INT >= 30) {
                            val bounds = windowManager.maximumWindowMetrics.bounds
                            val density = resources.displayMetrics.density
                            androidLayoutMode((bounds.width() / density).toInt(), (bounds.height() / density).toInt())
                        } else androidLayoutMode(configuration.screenWidthDp, configuration.screenHeightDp)
                        if (mode == AndroidLayoutMode.Pad) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    }
                }
            }
            // Either foreground surface can own immersive mode independently.
            val hideBars = playerLandscape || readerImmersive
            LaunchedEffect(hideBars) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                if (hideBars) {
                    controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                } else controller.show(WindowInsetsCompat.Type.systemBars())
            }
            val music by model.state.collectAsStateWithLifecycle()
            // Signed in: the account language wins. Signed out: follow the system language.
            val language = music.account?.language ?: if (music.connecting) null else "auto"
            LaunchedEffect(language) { if (language != null) AppLanguage.apply(this@MainActivity, language) }
            com.wildstring.app.diagnostics.FrameDiagnostics(window)
            var crashRecovery by rememberSaveable { mutableStateOf(CrashHandler.isCrashLoopDetected(this@MainActivity)) }
            if (crashRecovery) {
                CrashRecoveryScreen(
                    onContinue = {
                        CrashHandler.clearCrashLoop(this@MainActivity)
                        crashRecovery = false
                    },
                    onSignOut = {
                        CrashHandler.clearCrashLoop(this@MainActivity)
                        model.logout()
                        crashRecovery = false
                    },
                )
            } else {
                LaunchedEffect(Unit) {
                    kotlinx.coroutines.delay(5_000)
                    CrashHandler.markHealthyStart(this@MainActivity)
                }
                WildStringApp(model)
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalEbookIntent(intent)
    }

    private fun handleExternalEbookIntent(intent: Intent?) {
        when (val parsed = com.wildstring.app.data.extractExternalEbookIntent(this, intent)) {
            is com.wildstring.app.data.ExternalEbookParseResult.Ready -> model.queueExternalEbookImport(parsed.item)
            com.wildstring.app.data.ExternalEbookParseResult.Unsupported ->
                model.notify(AppLanguage.string(R.string.books_upload_unsupported_format))
            com.wildstring.app.data.ExternalEbookParseResult.Ignored -> Unit
        }
    }

    override fun onStart() {
        super.onStart()
        DiagnosticLog.record("app", "foreground")
        model.observeProgress(true)
    }
    override fun onStop() {
        DiagnosticLog.record("app", "background")
        model.observeProgress(false)
        super.onStop()
    }

    companion object {
        fun resumeIntent(context: Context): Intent =
            (context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent(context, MainActivity::class.java)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
    }
}
