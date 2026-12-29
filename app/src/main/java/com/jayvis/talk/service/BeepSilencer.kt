package com.jayvis.talk.service

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/** Briefly mutes the streams Android recognizers commonly use for start/stop beeps. */
object BeepSilencer {
    private val handler = Handler(Looper.getMainLooper())
    private var unmuteTask: Runnable? = null
    private val streams = intArrayOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("jayvis_beep_silencer", Context.MODE_PRIVATE)

    fun mute(context: Context) {
        val app = context.applicationContext
        unmuteTask?.let { handler.removeCallbacks(it) }
        unmuteTask = null
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val saved = prefs(app).getStringSet("muted", emptySet())!!.toMutableSet()
        for (s in streams) {
            try {
                if (!am.isStreamMute(s)) {
                    saved.add(s.toString())
                    // Persist before changing audio so a killed process can restore it later.
                    prefs(app).edit().putStringSet("muted", saved.toSet()).commit()
                    am.adjustStreamVolume(s, AudioManager.ADJUST_MUTE, 0)
                }
            } catch (_: Exception) {
                // Do Not Disturb or device policy can refuse volume changes.
            }
        }
        restoreSoon(app, 2000L)
    }

    fun restoreSoon(context: Context, delayMs: Long = 400L) {
        val app = context.applicationContext
        unmuteTask?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            unmuteTask = null
            restore(app)
        }
        unmuteTask = r
        handler.postDelayed(r, delayMs)
    }

    fun restore(context: Context) {
        val app = context.applicationContext
        unmuteTask?.let { handler.removeCallbacks(it) }
        unmuteTask = null
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val saved = prefs(app).getStringSet("muted", emptySet())!!.toSet()
        val remaining = mutableSetOf<String>()
        for (value in saved) {
            val s = value.toIntOrNull() ?: continue
            try {
                am.adjustStreamVolume(s, AudioManager.ADJUST_UNMUTE, 0)
            } catch (_: Exception) {
                remaining.add(value)
            }
        }
        prefs(app).edit().putStringSet("muted", remaining).apply()
    }
}
