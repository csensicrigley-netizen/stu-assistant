package com.stuassistant.app

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen

/**
 * Trampoline target for `.LauncherSystem` / `.LauncherLight` / `.LauncherDark` activity-aliases.
 *
 * Starting `.NativeActivity` directly as its own component ensures toggling the active launcher
 * alias in `LauncherThemeSync.syncLauncherAliasOnStop()` never matches the running task's
 * component identity and therefore never triggers AOSP's `finish-imm:disabled-package`.
 */
class LauncherEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // This activity only forwards the intent. Never show its empty post-splash window
        // between the system artwork and NativeActivity's first frame.
        installSplashScreen().setKeepOnScreenCondition { true }
        super.onCreate(savedInstanceState)
        val forward = Intent(this, NativeActivity::class.java).apply {
            action = intent?.action ?: Intent.ACTION_MAIN
            intent?.categories?.forEach { addCategory(it) }
            intent?.extras?.let { putExtras(it) }
            data = intent?.data
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
        }
        startActivity(forward)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        finish()
    }
}
