package com.jayvis.talk.core

/** Ordered recognizer engines shared by conversation and wake-word listening. */
class EngineRotation {
    private var current: RecognizerBackend? = null

    fun choose(available: List<RecognizerBackend>): RecognizerBackend {
        val c = current
        if (c != null && c in available) return c
        return available.firstOrNull() ?: RecognizerBackend.SYSTEM_DEFAULT
    }

    fun rotate(from: RecognizerBackend, available: List<RecognizerBackend>): RecognizerBackend {
        if (available.isEmpty()) {
            current = RecognizerBackend.SYSTEM_DEFAULT
        } else {
            val i = available.indexOf(from)
            current = if (i < 0) available.first() else available[(i + 1) % available.size]
        }
        return current!!
    }

    fun reset() {
        current = null
    }

    companion object {
        const val GOOGLE_APP = "com.google.android.googlequicksearchbox"
        const val SPEECH_SERVICES = "com.google.android.tts"

        fun order(components: List<RecognizerComponent>, onDeviceAvailable: Boolean): List<RecognizerBackend> {
            val list = mutableListOf<RecognizerBackend>()
            if (components.any { it.pkg == GOOGLE_APP }) list.add(RecognizerBackend.GOOGLE_APP)
            list.add(RecognizerBackend.SYSTEM_DEFAULT)
            if (components.any { it.pkg == SPEECH_SERVICES }) list.add(RecognizerBackend.SPEECH_SERVICES)
            if (onDeviceAvailable) list.add(RecognizerBackend.ON_DEVICE)
            return list
        }
    }
}

/** Detects a recognizer session in which the microphone level never changes. */
class SilentMicDetector {
    private var readyAt: Long? = null
    private var min = Float.POSITIVE_INFINITY
    private var max = Float.NEGATIVE_INFINITY
    var heardAudio: Boolean = false
        private set
    var samples: Int = 0
        private set

    fun reset() {
        readyAt = null
        min = Float.POSITIVE_INFINITY
        max = Float.NEGATIVE_INFINITY
        heardAudio = false
        samples = 0
    }

    fun onReady(now: Long) {
        if (readyAt == null) readyAt = now
    }

    fun onRms(rms: Float) {
        if (rms.isNaN() || rms.isInfinite()) return
        samples++
        min = minOf(min, rms)
        max = maxOf(max, rms)
        if (max - min >= 1.0f || rms > 0.5f) heardAudio = true
    }

    fun markAudio() {
        heardAudio = true
    }

    fun isSilent(now: Long): Boolean {
        val start = readyAt ?: return false
        return !heardAudio && now - start >= TIMEOUT_MS
    }

    companion object {
        const val TIMEOUT_MS = 4000L
        const val MESSAGE = "Mic is silent: another app (call, screen recorder, bubble) may be using the microphone"
    }
}
