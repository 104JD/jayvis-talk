package com.jayvis.talk.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.jayvis.talk.core.DayReminder
import org.json.JSONArray
import org.json.JSONObject

class SecurePrefs(context: Context) {
    private val appContext = context.applicationContext

    private val encryptedPrefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                "jayvis_talk_secure_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            appContext.getSharedPreferences("jayvis_talk_secure_fallback", Context.MODE_PRIVATE)
        }
    }

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("jayvis_talk_prefs", Context.MODE_PRIVATE)

    var apiKey: String
        get() {
            val fallback = appContext.getSharedPreferences("jayvis_talk_secure_fallback", Context.MODE_PRIVATE)
            val stored = try {
                encryptedPrefs.getString(KEY_API, null)
            } catch (_: Exception) {
                null
            }
            return com.jayvis.talk.core.GeminiSupport.cleanKey(
                stored ?: fallback.getString(KEY_API, "").orEmpty()
            )
        }
        set(value) {
            val clean = com.jayvis.talk.core.GeminiSupport.cleanKey(value)
            val changed = clean != apiKey
            encryptedPrefs.edit().putString(KEY_API, clean).apply()
            if (changed) GeminiClient.clearCache(appContext)
        }

    var modelName: String
        get() {
            val saved = prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().trim()
            // v1.0.0 default; retired models are routed/removed by Google, so move to a current flash model.
            if (saved.isEmpty() || saved in RETIRED_DEFAULTS) return DEFAULT_MODEL
            return saved
        }
        set(value) {
            prefs.edit().putString(KEY_MODEL, value.trim().ifBlank { DEFAULT_MODEL }).apply()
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

    var useGoogleSpeechEngine: Boolean
        get() = prefs.getBoolean("use_google_speech_engine", false)
        set(value) {
            prefs.edit().putBoolean("use_google_speech_engine", value).apply()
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
        const val DEFAULT_MODEL = "gemini-3.6-flash"
        const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
        val MODEL_FALLBACKS = listOf("gemini-3.6-flash", "gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-flash-latest")
        private val RETIRED_DEFAULTS = setOf("gemini-2.5-flash", "gemini-2.0-flash")
        private const val KEY_API = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model"
        private const val KEY_LANG = "language_mode"
        private const val KEY_ALWAYS_LISTEN = "always_listen"
        private const val KEY_WAKE_PHRASE = "wake_phrase_enabled"
        private const val KEY_LAST_SYNC = "last_calendar_sync"
        private const val KEY_REMINDERS_DAY = "reminders_day_key"
        private const val KEY_REMINDERS_JSON = "reminders_json"
    }
}
