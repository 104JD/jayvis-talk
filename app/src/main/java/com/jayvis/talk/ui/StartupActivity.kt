package com.jayvis.talk.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.jayvis.talk.data.AssistantControl
import com.jayvis.talk.service.JayvisVoiceService
import com.jayvis.talk.service.StartupSupport

class StartupActivity : Activity() {
    private var started = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AssistantControl.isOff(this)) finish()
    }

    override fun onResume() {
        super.onResume()
        if (started || isFinishing) return
        started = true
        try {
            if (!AssistantControl.isOff(this)) {
                ContextCompat.startForegroundService(this, Intent(this, JayvisVoiceService::class.java).apply {
                    action = JayvisVoiceService.ACTION_START_STANDBY
                    putExtra(JayvisVoiceService.EXTRA_FROM_VISIBLE_APP, true)
                })
            }
        } catch (_: Exception) {
            StartupSupport.notifyNeeded(this)
        }
        Handler(Looper.getMainLooper()).postDelayed({
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }, 800L)
    }
}
