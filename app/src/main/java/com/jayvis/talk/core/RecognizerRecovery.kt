package com.jayvis.talk.core

data class RecognizerComponent(val pkg: String, val cls: String)

enum class RecognizerBackend { GOOGLE_OR_DEFAULT, ON_DEVICE, GOOGLE_APP, SYSTEM_DEFAULT, SPEECH_SERVICES }

/** Pure recovery policy shared by wake-phrase and conversation listening. */
class RecognizerRecovery {
    var consecutiveFailures: Int = 0
        private set
    var paused: Boolean = false
        private set
    private var onlineFailures = 0
    private var wakeOnlineFallback = false

    data class Action(val delayMs: Long, val stop: Boolean)

    private var conversationOnDevice = false

    fun choose(wake: Boolean, onDeviceAvailable: Boolean): RecognizerBackend {
        if (!onDeviceAvailable) return RecognizerBackend.GOOGLE_OR_DEFAULT
        if (wake) return if (wakeOnlineFallback) RecognizerBackend.GOOGLE_OR_DEFAULT else RecognizerBackend.ON_DEVICE
        return if (conversationOnDevice) RecognizerBackend.ON_DEVICE else RecognizerBackend.GOOGLE_OR_DEFAULT
    }

    fun onFailure(error: Int, wake: Boolean, used: RecognizerBackend, onDeviceAvailable: Boolean): Action {
        if (error == ListenLoopPolicy.ERROR_INSUFFICIENT_PERMISSIONS) {
            paused = true
            return Action(0L, true)
        }
        consecutiveFailures++
        if (wake) {
            if (used == RecognizerBackend.ON_DEVICE &&
                (error == ListenLoopPolicy.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == ListenLoopPolicy.ERROR_LANGUAGE_UNAVAILABLE)
            ) {
                // The on-device language pack is missing: allow one fallback, still within the limit.
                wakeOnlineFallback = true
            } else if (used == RecognizerBackend.ON_DEVICE && consecutiveFailures >= 2) {
                wakeOnlineFallback = true
            }
        } else {
            if (used == RecognizerBackend.GOOGLE_OR_DEFAULT) {
                onlineFailures++
                if (onlineFailures >= 2 && onDeviceAvailable) conversationOnDevice = true
            } else if (error == ListenLoopPolicy.ERROR_LANGUAGE_NOT_SUPPORTED ||
                error == ListenLoopPolicy.ERROR_LANGUAGE_UNAVAILABLE
            ) {
                conversationOnDevice = false
            }
        }
        if (consecutiveFailures >= MAX_FAILURES) {
            paused = true
            return Action(0L, true)
        }
        return Action(backoffMs(consecutiveFailures), false)
    }

    fun onSuccess() {
        consecutiveFailures = 0
        onlineFailures = 0
    }

    fun reset() {
        consecutiveFailures = 0
        onlineFailures = 0
        paused = false
        conversationOnDevice = false
        wakeOnlineFallback = false
    }

    companion object {
        const val MAX_FAILURES = 3
        const val RELEASE_GAP_MS = 600L
        const val WAKE_RESTART_GAP_MS = 1200L
        const val READY_TIMEOUT_MS = 3000L
        const val RESULT_TIMEOUT_MS = 12000L
        const val WATCHDOG_NO_RESPONSE = 100
        const val UPDATE_MESSAGE = "Please update the Google app and Speech Services by Google from Play Store"

        fun backoffMs(failures: Int): Long {
            if (failures <= 0) return RELEASE_GAP_MS
            val shift = (failures - 1).coerceAtMost(3)
            return (1000L shl shift).coerceAtMost(8000L)
        }

        fun selectGoogle(components: List<RecognizerComponent>): RecognizerComponent? {
            for (pkg in listOf(
                "com.google.android.googlequicksearchbox",
                "com.google.android.tts",
                "com.google.android.as"
            )) {
                components.firstOrNull { it.pkg == pkg }?.let { return it }
            }
            return null
        }

        fun micLevel(rms: Float): Int {
            if (rms.isNaN() || rms.isInfinite()) return 0
            return (((rms + 2f) / 12f) * 100f).toInt().coerceIn(0, 100)
        }
    }
}

class MicTrail {
    private val events = mutableListOf<String>()
    private var backend = ""
    private var mode = ""
    private var note = ""
    private var counter = 0

    fun start(wake: Boolean, backendName: String) {
        counter++
        backend = backendName
        mode = if (wake) "wake word" else "conversation"
        events.clear()
        events.add("opening")
        note = ""
    }

    fun updateBackend(value: String) {
        backend = value
    }

    fun setNote(value: String) {
        note = value
    }

    fun add(event: String) {
        if (events.lastOrNull() == event) return
        events.add(event)
        while (events.size > 6) events.removeAt(0)
    }

    fun text(): String =
        if (counter == 0) "Mic: not started" else "Mic #" + counter + " (" + mode + ", " + backend + "): " + events.joinToString(" → ") +
            (if (note.isNotEmpty()) ". Note: " + note else "")
}
