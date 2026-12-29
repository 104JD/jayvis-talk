package com.jayvis.talk.data

import android.content.Context

/** Persistent user choice. Only an explicit action turns Jayvis back on. */
object AssistantControl {
    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences("jayvis_control", Context.MODE_PRIVATE)

    fun isOff(c: Context): Boolean = prefs(c).getBoolean("off", false)

    fun setOff(c: Context, off: Boolean) {
        prefs(c).edit().putBoolean("off", off).commit()
    }
}
