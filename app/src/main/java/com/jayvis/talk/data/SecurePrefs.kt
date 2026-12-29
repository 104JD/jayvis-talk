package com.jayvis.talk.data

import android.content.Context
import android.content.SharedPreferences
import com.jayvis.talk.core.DayReminder
import org.json.JSONArray
import org.json.JSONObject

class SecurePrefs(context: Context) {
    private val appContext = context.applicationContext

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("jayvis_talk_prefs", Context.MODE_PRIVATE)

    init {
        if (!prefs.getBoolean("offline_migration_130", false)) {
            Thread {
                try {
                    for (name in listOf("jayvis_talk_secure_prefs", "jayvis_talk_secure_fallback")) {
                        if (android.os.Build.VERSION.SDK_INT >= 24) appContext.deleteSharedPreferences(name)
                    }
                    prefs.edit().remove("gemini_model").remove("use_google_speech_engine")
                        .putBoolean("offline_migration_130", true).apply()
                } catch (_: Exception) {}
            }.start()
        }
    }

    /** "auto", "en-IN", or "hi-IN" */
    var languageMode: String
        get() = prefs.getString(KEY_LANG, "auto") ?: "auto"
        set(value) {
            prefs.edit().putString(KEY_LANG, value).apply()
        }

    var alwaysListenInApp: Boolean
        get() = prefs.getBoolean(KEY_ALWAYS_LISTEN, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ALWAYS_LISTEN, value).apply()
        }

    var wakePhraseEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_PHRASE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_WAKE_PHRASE, value).apply()
        }

    var lastCalendarSyncEpochMs: Long
        get() = prefs.getLong(KEY_LAST_SYNC, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_SYNC, value).apply()
        }

    fun saveTodayReminders(dayKey: String, reminders: List<DayReminder>) {
        val arr = JSONArray()
        for (r in reminders) {
            arr.put(
                JSONObject().apply {
                    put("hour", r.hour)
                    put("minute", r.minute)
                    put("text", r.text)
                    if (r.url != null) put("url", r.url)
                }
            )
        }
        prefs.edit()
            .putString(KEY_REMINDERS_DAY, dayKey)
            .putString(KEY_REMINDERS_JSON, arr.toString())
            .apply()
    }

    fun loadTodayReminders(dayKey: String): List<DayReminder> {
        if (prefs.getString(KEY_REMINDERS_DAY, "") != dayKey) return emptyList()
        val raw = prefs.getString(KEY_REMINDERS_JSON, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<DayReminder>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    DayReminder(
                        hour = obj.getInt("hour"),
                        minute = obj.getInt("minute"),
                        text = obj.getString("text"),
                        url = if (obj.has("url") && !obj.isNull("url")) obj.getString("url") else null
                    )
                )
            }
            list.sortedBy { it.minuteOfDay }
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val KEY_LANG = "language_mode"
        private const val KEY_ALWAYS_LISTEN = "always_listen"
        private const val KEY_WAKE_PHRASE = "wake_phrase_enabled"
        private const val KEY_LAST_SYNC = "last_calendar_sync"
        private const val KEY_REMINDERS_DAY = "reminders_day_key"
        private const val KEY_REMINDERS_JSON = "reminders_json"
    }
}
