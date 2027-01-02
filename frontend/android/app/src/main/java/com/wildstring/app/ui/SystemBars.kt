package com.wildstring.app.ui

import android.os.Build
import android.view.Window
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

@Suppress("DEPRECATION")
internal fun Window.applySystemBarAppearance(dark: Boolean) {
    if (Build.VERSION.SDK_INT >= 29) {
        isNavigationBarContrastEnforced = false
        isStatusBarContrastEnforced = false
    }
    WindowCompat.getInsetsController(this, decorView).apply {
        isAppearanceLightStatusBars = !dark
        isAppearanceLightNavigationBars = !dark
    }
}

/** Dialog and ModalBottomSheet each own a window. Apply the theme after Compose sets its flags. */
@Composable
internal fun DialogSystemBars(edgeToEdge: Boolean = false, dark: Boolean = LocalDarkAppearance.current) {
    val view = LocalView.current
    LaunchedEffect(view, edgeToEdge, dark) {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@LaunchedEffect
        if (edgeToEdge) WindowCompat.enableEdgeToEdge(window)
        window.applySystemBarAppearance(dark)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun systemBarSheetProperties(shouldDismissOnBackPress: Boolean = true): ModalBottomSheetProperties {
    val light = !LocalDarkAppearance.current
    return ModalBottomSheetProperties(
        isAppearanceLightStatusBars = light,
        isAppearanceLightNavigationBars = light,
        shouldDismissOnBackPress = shouldDismissOnBackPress,
    )
}
