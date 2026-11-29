package com.adm.core.ui.util

import android.app.Activity
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

/**
 * A Composable effect that enables [WindowManager.LayoutParams.FLAG_SECURE] on the current Window
 * when entering the screen and clears it when leaving the screen via [DisposableEffect].
 *
 * KDoc: FLAG_SECURE blocks screenshot capturing and prevents the app content from displaying
 * in recent apps / task switcher previews. However, it cannot prevent a user from taking a photo
 * using an external physical camera device, nor can it guarantee protection on rooted/compromised devices.
 */
@Composable
fun SecureWindowEffect() {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
