package com.jayvis.talk.ui

import android.app.Activity
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import com.jayvis.talk.data.AssistantControl
import com.jayvis.talk.service.ExternalLauncher

/** Wakes the display for a command the user requested, then opens the requested app. */
class LaunchActivity : Activity() {
    private var handled = false

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        val target: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(ExternalLauncher.EXTRA_TARGET, Intent::class.java)
        } else {
            intent.getParcelableExtra(ExternalLauncher.EXTRA_TARGET)
        }
        val created = intent.getLongExtra(ExternalLauncher.EXTRA_CREATED, 0L)
        if (target == null || AssistantControl.isOff(this) ||
            SystemClock.elapsedRealtime() - created > ExternalLauncher.LAUNCH_EXPIRY_MS) {
            ExternalLauncher.cancelPending(this)
            finish()
            return
        }
        val open = {
            if (!handled) {
                handled = true
                if (!AssistantControl.isOff(this)) {
                    try {
                        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(target)
                        ExternalLauncher.cancelPending(this)
                    } catch (_: Exception) {
                        ExternalLauncher.showTapNotification(this, target, intent.getStringExtra(ExternalLauncher.EXTRA_LABEL) ?: "Open app")
                    }
                } else {
                    ExternalLauncher.cancelPending(this)
                }
                finish()
            }
        }
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguard.isKeyguardLocked && Build.VERSION.SDK_INT >= 26) {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { open() }
                override fun onDismissCancelled() {
                    ExternalLauncher.showTapNotification(this@LaunchActivity, target, intent.getStringExtra(ExternalLauncher.EXTRA_LABEL) ?: "Open app")
                    finish()
                }
                override fun onDismissError() {
                    ExternalLauncher.showTapNotification(this@LaunchActivity, target, intent.getStringExtra(ExternalLauncher.EXTRA_LABEL) ?: "Open app")
                    finish()
                }
            })
        } else {
            open()
        }
    }
}
