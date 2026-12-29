package com.jayvis.talk.service

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.jayvis.talk.core.RecognizerBackend
import com.jayvis.talk.core.RecognizerComponent
import com.jayvis.talk.core.RecognizerRecovery

/**
 * The only owner of SpeechRecognizer in the app. Both wake-word and conversation listening
 * go through this process-wide controller. Every call is on the main thread, and the previous
 * recognizer is always fully destroyed, followed by a cooldown, before another is created.
 */
object RecognizerController {
    interface Callbacks {
        fun onStarting(backendLabel: String)
        fun onReady()
        fun onBeginning()
        fun onLevel(level: Int)
        fun onEnd()
        fun onPartial(matches: List<String>)
        fun onResults(matches: List<String>)
        fun onError(error: Int)
        fun onUnavailable(message: String)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var generation = 0
    private var pending: Runnable? = null
    private var nextAllowedAt = 0L
    private var appContext: Context? = null

    val activeCount: Int get() = if (recognizer == null) 0 else 1

    private fun checkMain() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Recognizer must be used on the main thread" }
    }

    fun release(cooldownMs: Long = RecognizerRecovery.RELEASE_GAP_MS) {
        checkMain()
        pending?.let { handler.removeCallbacks(it) }
        pending = null
        generation++
        val old = recognizer
        recognizer = null
        if (old != null) {
            appContext?.let { BeepSilencer.mute(it) }
            try { old.cancel() } catch (_: Exception) {}
            try { old.destroy() } catch (_: Exception) {}
            appContext?.let { BeepSilencer.restoreSoon(it) }
            nextAllowedAt = maxOf(nextAllowedAt, SystemClock.elapsedRealtime() + cooldownMs)
        } else {
            // Preserve an existing longer cooldown (for example after a disconnect).
            if (cooldownMs > RecognizerRecovery.RELEASE_GAP_MS) {
                nextAllowedAt = maxOf(nextAllowedAt, SystemClock.elapsedRealtime() + cooldownMs)
            }
        }
    }

    fun start(
        context: Context,
        intent: Intent,
        backend: RecognizerBackend,
        delayMs: Long,
        callbacks: Callbacks
    ) {
        checkMain()
        release()
        val myGeneration = generation
        val app = context.applicationContext
        val wait = maxOf(delayMs, nextAllowedAt - SystemClock.elapsedRealtime(), 0L)
        val r = Runnable {
            pending = null
            if (myGeneration != generation) return@Runnable
            create(app, intent, backend, myGeneration, callbacks)
        }
        pending = r
        handler.postDelayed(r, wait)
    }

    fun stopListening() {
        checkMain()
        if (recognizer != null) appContext?.let { BeepSilencer.mute(it) }
        try { recognizer?.stopListening() } catch (_: Exception) {}
        appContext?.let { BeepSilencer.restoreSoon(it, 1000L) }
    }

    @SuppressLint("NewApi")
    private fun create(
        context: Context,
        intent: Intent,
        backend: RecognizerBackend,
        myGeneration: Int,
        cb: Callbacks
    ) {
        try {
            val components = findComponents(context)
            val google = RecognizerRecovery.selectGoogle(components)
            var used = backend
            if (used == RecognizerBackend.ON_DEVICE && !onDeviceAvailable(context)) {
                used = RecognizerBackend.GOOGLE_OR_DEFAULT
            }
            if (used != RecognizerBackend.ON_DEVICE &&
                !(SpeechRecognizer.isRecognitionAvailable(context) || components.isNotEmpty())
            ) {
                cb.onUnavailable("Speech service missing. Install or enable the Google app and Speech Services by Google.")
                return
            }
            check(recognizer == null)

            appContext = context
            val created: SpeechRecognizer
            val label: String
            when {
                used == RecognizerBackend.ON_DEVICE -> {
                    created = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    label = "on-device"
                }
                google != null -> {
                    created = SpeechRecognizer.createSpeechRecognizer(context, ComponentName(google.pkg, google.cls))
                    label = shortName(google.pkg)
                }
                else -> {
                    created = SpeechRecognizer.createSpeechRecognizer(context)
                    label = "phone default"
                }
            }
            recognizer = created
            cb.onStarting(label)
            created.setRecognitionListener(Listener(myGeneration, cb, context))
            BeepSilencer.mute(context)
            created.startListening(intent)
        } catch (e: Exception) {
            BeepSilencer.restore(context)
            val old = recognizer
            recognizer = null
            try { old?.destroy() } catch (_: Exception) {}
            nextAllowedAt = maxOf(nextAllowedAt, SystemClock.elapsedRealtime() + RecognizerRecovery.backoffMs(2))
            cb.onUnavailable("Could not start listening: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    fun onDeviceAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        return try {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun findComponents(context: Context): List<RecognizerComponent> {
        return try {
            context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), PackageManager.MATCH_DEFAULT_ONLY)
                .plus(context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0))
                .mapNotNull { it.serviceInfo }
                .filter { it.enabled && it.exported && it.applicationInfo.enabled }
                .map { RecognizerComponent(it.packageName, it.name) }
                .distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun shortName(pkg: String): String = when (pkg) {
        "com.google.android.googlequicksearchbox" -> "Google"
        "com.google.android.tts" -> "Speech Services by Google"
        "com.google.android.as" -> "Google on-device"
        else -> pkg.substringAfterLast('.')
    }

    private class Listener(private val id: Int, private val cb: Callbacks, private val context: Context) : RecognitionListener {
        private fun run(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (id == generation) block()
            } else {
                handler.post { if (id == generation) block() }
            }
        }

        private fun texts(b: Bundle?): List<String> =
            b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.toList() ?: emptyList()

        override fun onReadyForSpeech(params: Bundle?) = run {
            BeepSilencer.restoreSoon(context)
            cb.onReady()
        }
        override fun onBeginningOfSpeech() = run { cb.onBeginning() }
        override fun onRmsChanged(rmsdB: Float) = run { cb.onLevel(RecognizerRecovery.micLevel(rmsdB)) }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() = run { cb.onEnd() }
        override fun onError(error: Int) = run {
            finishCurrent()
            cb.onError(error)
        }
        override fun onResults(results: Bundle?) = run {
            finishCurrent()
            cb.onResults(texts(results))
        }
        override fun onPartialResults(partialResults: Bundle?) = run { cb.onPartial(texts(partialResults)) }
        override fun onEvent(eventType: Int, params: Bundle?) {}

        private fun finishCurrent() {
            // Final callbacks don't need cancel(); destroy the finished recognizer.
            val old = recognizer
            recognizer = null
            generation++
            BeepSilencer.mute(context)
            try { old?.destroy() } catch (_: Exception) {}
            BeepSilencer.restoreSoon(context)
            nextAllowedAt = maxOf(nextAllowedAt, SystemClock.elapsedRealtime() + RecognizerRecovery.RELEASE_GAP_MS)
        }
    }
}
