package com.jayvis.talk.ui

import android.content.Intent
import android.view.KeyEvent
import com.jayvis.talk.service.JayvisVoiceService

object SpeechInterruptUi {
    fun consumeNotificationTap(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(JayvisVoiceService.EXTRA_STOP_SPEAKING, false) != true) return false
        intent.removeExtra(JayvisVoiceService.EXTRA_STOP_SPEAKING)
        JayvisVoiceService.interruptCurrentSpeech()
        return true
    }

    fun volumeKey(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            JayvisVoiceService.interruptCurrentSpeech()
        }
        // Preserve normal volume adjustment.
        return false
    }
}
