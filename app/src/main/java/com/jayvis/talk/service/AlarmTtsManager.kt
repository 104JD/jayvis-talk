package com.jayvis.talk.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.jayvis.talk.core.TextChunker
import java.util.Locale
import java.util.UUID

class AlarmTtsManager(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var tts: TextToSpeech? = null
    private var isReady = false
    private var savedAlarmVolume: Int? = null
    private var focusRequest: AudioFocusRequest? = null

    private var pendingChunks: MutableList<String> = mutableListOf()
    private var currentUtteranceBatchId: String = ""
    private var onCompleteCallback: (() -> Unit)? = null
    private var pendingSpeakRequest: (() -> Unit)? = null

    private val alarmAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private var waitingForRoute: Runnable? = null
    private var speechWatchdog: Runnable? = null

    init {
        initEngine()
    }

    private fun initEngine() {
        tts = TextToSpeech(context.applicationContext) { status ->
            isReady = (status == TextToSpeech.SUCCESS)
            if (isReady) {
                configureEngine()
                val req = pendingSpeakRequest
                pendingSpeakRequest = null
                if (req != null) mainHandler.post(req)
            }
        }
    }

    private fun configureEngine() {
        val engine = tts ?: return
        engine.setAudioAttributes(alarmAttributes)
        engine.setSpeechRate(0.90f)
        engine.setPitch(1.03f)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                mainHandler.post { handleChunkFinished(utteranceId) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post { handleChunkError(utteranceId) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post { handleChunkError(utteranceId) }
            }
        })
    }

    fun speak(
        text: String,
        preferredLanguage: String = "auto",
        boostAlarmVolume: Boolean = false,
        onComplete: () -> Unit
    ) {
        val chunks = TextChunker.splitIntoChunks(text)
        if (chunks.isEmpty()) {
            mainHandler.post(onComplete)
            return
        }

        waitingForRoute?.let { mainHandler.removeCallbacks(it) }
        waitingForRoute = null
        if (BluetoothAudio.connecting) {
            stopInternal(restoreVolume = true)
            val began = android.os.SystemClock.elapsedRealtime()
            val wait = object : Runnable {
                override fun run() {
                    waitingForRoute = null
                    if (BluetoothAudio.connecting && android.os.SystemClock.elapsedRealtime() - began < 4000L) {
                        waitingForRoute = this
                        mainHandler.postDelayed(this, 100L)
                    } else {
                        if (BluetoothAudio.connecting) BluetoothAudio.fallbackToPhoneMic("Bluetooth mic did not connect")
                        speak(text, preferredLanguage, boostAlarmVolume, onComplete)
                    }
                }
            }
            waitingForRoute?.let { mainHandler.removeCallbacks(it) }
            waitingForRoute = wait
            mainHandler.postDelayed(wait, 100L)
            return
        }

        if (!isReady) {
            pendingSpeakRequest = {
                speak(text, preferredLanguage, boostAlarmVolume, onComplete)
            }
            if (tts == null) initEngine()
            // Safety fallback if TTS takes too long to bind
            mainHandler.postDelayed({
                if (!isReady && pendingSpeakRequest != null) {
                    val req = pendingSpeakRequest
                    pendingSpeakRequest = null
                    if (isReady) req?.invoke() else onComplete()
                }
            }, 4000L)
            return
        }

        stopInternal(restoreVolume = true)
        onCompleteCallback = onComplete
        pendingChunks = chunks.toMutableList()
        currentUtteranceBatchId = UUID.randomUUID().toString().take(8)

        requestAudioFocus()
        if (boostAlarmVolume && !BluetoothAudio.bluetooth) {
            boostVolumeToMax()
        }

        val batch = currentUtteranceBatchId
        val timeout = Runnable {
            if (currentUtteranceBatchId == batch && onCompleteCallback != null) {
                try { tts?.stop() } catch (_: Exception) {}
                finishBatch()
            }
        }
        speechWatchdog = timeout
        mainHandler.postDelayed(timeout, (15_000L + text.length * 110L).coerceAtMost(120_000L))

        selectBestVoice(text, preferredLanguage)
        speakNextChunk()
    }

    fun stop() {
        waitingForRoute?.let { mainHandler.removeCallbacks(it) }
        waitingForRoute = null
        pendingSpeakRequest = null
        stopInternal(restoreVolume = true)
    }

    fun shutdown() {
        stop()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        isReady = false
    }

    private fun selectBestVoice(text: String, preferredLanguage: String) {
        val engine = tts ?: return
        val targetLocale = when {
            TextChunker.containsDevanagari(text) -> Locale("hi", "IN")
            preferredLanguage == "hi-IN" -> Locale("hi", "IN")
            else -> Locale("en", "IN")
        }
        val res = engine.setLanguage(targetLocale)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.setLanguage(Locale("en", "IN"))
        }
        try {
            val voices = engine.voices ?: return
            val preferred = voices.firstOrNull { v ->
                v.locale.language == targetLocale.language &&
                    v.locale.country == targetLocale.country &&
                    !v.isNetworkConnectionRequired
            } ?: voices.firstOrNull { v ->
                v.locale.language == targetLocale.language && v.locale.country == targetLocale.country
            }
            if (preferred != null) {
                engine.voice = preferred
            }
        } catch (_: Exception) {
        }
    }

    private fun speakNextChunk() {
        val engine = tts
        if (engine == null || pendingChunks.isEmpty()) {
            finishBatch()
            return
        }
        val chunk = pendingChunks.removeAt(0)
        val uttId = "$currentUtteranceBatchId-${pendingChunks.size}"
        engine.setAudioAttributes(currentAttributes())
        val stream = when {
            BluetoothAudio.bluetooth && BluetoothAudio.communicationOutput -> AudioManager.STREAM_VOICE_CALL
            BluetoothAudio.bluetooth -> AudioManager.STREAM_MUSIC
            else -> AudioManager.STREAM_ALARM
        }
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, stream)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val result = engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, params, uttId)
        if (result == TextToSpeech.ERROR) {
            finishBatch()
        }
    }

    private fun handleChunkFinished(utteranceId: String?) {
        if (utteranceId == null || !utteranceId.startsWith(currentUtteranceBatchId)) return
        if (pendingChunks.isNotEmpty()) {
            speakNextChunk()
        } else {
            finishBatch()
        }
    }

    private fun handleChunkError(utteranceId: String?) {
        if (utteranceId != null && !utteranceId.startsWith(currentUtteranceBatchId)) return
        finishBatch()
    }

    private fun finishBatch() {
        speechWatchdog?.let { mainHandler.removeCallbacks(it) }
        speechWatchdog = null
        val cb = onCompleteCallback
        onCompleteCallback = null
        pendingChunks.clear()
        restoreAlarmVolume()
        abandonAudioFocus()
        cb?.invoke()
    }

    private fun stopInternal(restoreVolume: Boolean) {
        speechWatchdog?.let { mainHandler.removeCallbacks(it) }
        speechWatchdog = null
        currentUtteranceBatchId = ""
        pendingChunks.clear()
        onCompleteCallback = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        if (restoreVolume) {
            restoreAlarmVolume()
        }
        abandonAudioFocus()
    }

    private fun boostVolumeToMax() {
        try {
            if (savedAlarmVolume == null) {
                savedAlarmVolume = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            }
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
        } catch (_: Exception) {
        }
    }

    private fun restoreAlarmVolume() {
        val prev = savedAlarmVolume ?: return
        savedAlarmVolume = null
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, prev, 0)
        } catch (_: Exception) {
        }
    }

    private fun currentAttributes(): AudioAttributes {
        if (!BluetoothAudio.bluetooth) return alarmAttributes
        return AudioAttributes.Builder()
            .setUsage(
                if (BluetoothAudio.communicationOutput) AudioAttributes.USAGE_VOICE_COMMUNICATION
                else AudioAttributes.USAGE_MEDIA
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private fun requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(currentAttributes())
                    .build()
                focusRequest = req
                audioManager.requestAudioFocus(req)
            }
        } catch (_: Exception) {
        }
    }

    private fun abandonAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                focusRequest = null
            }
        } catch (_: Exception) {
        }
    }
}
