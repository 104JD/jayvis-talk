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
    private var volumeRestoredAt = 0L

    fun restoringVolume(): Boolean =
        volumeRestoredAt != 0L && android.os.SystemClock.elapsedRealtime() - volumeRestoredAt < 1000L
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

    var lastVoiceMissing = false
        private set

    fun speak(
        text: String,
        preferredLanguage: String = "auto",
        boostAlarmVolume: Boolean = false,
        onComplete: () -> Unit
    ) {
        lastVoiceMissing = false
        when (com.jayvis.talk.core.SpeechPolicy.decide(text, com.jayvis.talk.data.AssistantControl.isOff(context))) {
            com.jayvis.talk.core.SpeechDecision.OFF -> {
                stop()
                return
            }
            com.jayvis.talk.core.SpeechDecision.SILENT_NETWORK_ERROR -> {
                stop()
                JayvisRuntimeBus.update { it.copy(lastError = "") }
                mainHandler.post {
                    if (!com.jayvis.talk.data.AssistantControl.isOff(context)) onComplete()
                }
                return
            }
            com.jayvis.talk.core.SpeechDecision.SPEAK -> Unit
        }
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
            val pending = {
                speak(text, preferredLanguage, boostAlarmVolume, onComplete)
            }
            pendingSpeakRequest = pending
            if (tts == null) initEngine()
            // Safety fallback if TTS takes too long to bind
            mainHandler.postDelayed({
                if (pendingSpeakRequest === pending) {
                    pendingSpeakRequest = null
                    if (isReady) pending()
                    else if (!com.jayvis.talk.data.AssistantControl.isOff(context)) onComplete()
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

        if (!selectBestVoice(text, preferredLanguage)) {
            JayvisRuntimeBus.update {
                it.copy(lastError = if (TextChunker.containsDevanagari(text))
                    "Install an offline Hindi voice in Android text-to-speech settings."
                else "Install an offline English voice in Android text-to-speech settings.")
            }
            // A missing consent question must not lead to disclosure of the reminder.
            lastVoiceMissing = true
            if (text == com.jayvis.talk.core.VoiceRules.OPENER) {
                onCompleteCallback = null
            }
            finishBatch()
            return
        }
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

    private fun selectBestVoice(text: String, preferredLanguage: String): Boolean {
        val engine = tts ?: return false
        val hindi = TextChunker.containsDevanagari(text) ||
            (preferredLanguage == "hi-IN" && TextChunker.containsDevanagari(text))
        val target = if (hindi) Locale("hi", "IN") else Locale("en", "IN")
        try {
            val voices = (engine.voices ?: emptySet()).filter { v ->
                v.locale.language == target.language &&
                    !v.isNetworkConnectionRequired &&
                    !(v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) ?: false)
            }
            val preferred = voices.sortedWith(
                compareByDescending<android.speech.tts.Voice> { it.locale.country == target.country }
                    .thenByDescending { it.quality }
                    .thenBy { it.name }
            ).firstOrNull() ?: return false
            return engine.setVoice(preferred) == TextToSpeech.SUCCESS
        } catch (_: Exception) {
            return false
        }
    }

    private var currentChunk: String? = null
    private var currentId: String = ""
    private var sequence = 0
    private var synthesizing = false
    private var player: android.media.MediaPlayer? = null
    private var playerReady = false
    private var speechFile: java.io.File? = null
    private var synthesized = false
    private var rerouteWait: Runnable? = null

    fun isSpeaking(): Boolean =
        waitingForRoute != null || pendingSpeakRequest != null || onCompleteCallback != null

    private fun speakNextChunk() {
        clearChunkOutput()
        val engine = tts
        if (engine == null || pendingChunks.isEmpty()) {
            finishBatch()
            return
        }
        playChunk(pendingChunks.removeAt(0))
    }

    @Suppress("DEPRECATION")
    private fun playChunk(chunk: String, allowSynthesis: Boolean = true) {
        val engine = tts
        if (engine == null) {
            finishBatch()
            return
        }
        if (com.jayvis.talk.data.AssistantControl.isOff(context)) {
            stop()
            return
        }
        currentChunk = chunk
        currentId = currentUtteranceBatchId + "-" + (++sequence)
        val uttId = currentId
        BluetoothAudio.refresh()
        engine.setAudioAttributes(currentAttributes())
        if (BluetoothAudio.bluetooth && allowSynthesis) {
            val file = java.io.File(context.cacheDir, "speech-" + UUID.randomUUID() + ".wav")
            speechFile = file
            synthesizing = true
            synthesized = false
            val result = try {
                engine.synthesizeToFile(chunk, Bundle(), file, uttId)
            } catch (_: Exception) {
                TextToSpeech.ERROR
            }
            if (result == TextToSpeech.ERROR) {
                clearChunkOutput()
                playChunk(chunk, allowSynthesis = false)
            }
            return
        }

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
        if (result == TextToSpeech.ERROR) finishBatch()
    }

    private fun playSynthesized(position: Int = 0) {
        val file = speechFile ?: run { finishBatch(); return }
        val chunk = currentChunk ?: return
        val id = currentId
        releasePlayer()
        try {
            val mp = android.media.MediaPlayer()
            player = mp
            mp.setAudioAttributes(currentAttributes())
            mp.setDataSource(file.absolutePath)
            val device = if (BluetoothAudio.bluetooth) BluetoothAudio.outputDevice() else BluetoothAudio.phoneSpeaker()
            if (Build.VERSION.SDK_INT >= 28 && device != null) mp.setPreferredDevice(device)
            mp.setOnPreparedListener {
                if (player !== mp || currentId != id) return@setOnPreparedListener
                if (com.jayvis.talk.data.AssistantControl.isOff(context)) {
                    stop()
                    return@setOnPreparedListener
                }
                try {
                    playerReady = true
                    if (position > 0) mp.seekTo(position)
                    mp.start()
                } catch (_: Exception) {
                    fallbackPlayback()
                }
            }
            mp.setOnCompletionListener {
                if (player === mp && currentId == id) completeChunk()
            }
            mp.setOnErrorListener { _, _, _ ->
                if (player === mp && currentId == id) fallbackPlayback()
                true
            }
            mp.prepareAsync()
        } catch (_: Exception) {
            clearChunkOutput()
            playChunk(chunk, allowSynthesis = false)
        }
    }

    private fun fallbackPlayback() {
        val chunk = currentChunk
        clearChunkOutput()
        if (chunk != null) playChunk(chunk, allowSynthesis = false) else finishBatch()
    }

    /** Move an ongoing utterance when Bluetooth connects or disconnects. */
    fun reroute() {
        if (com.jayvis.talk.data.AssistantControl.isOff(context)) return
        val chunk = currentChunk ?: return
        if (onCompleteCallback == null) return
        val position = try {
            if (playerReady && player != null) player!!.currentPosition else 0
        } catch (_: Exception) { 0 }
        val keepFile = if (synthesized && speechFile != null && position > 0) position else previousPosition
        previousPosition = keepFile

        releasePlayer()
        try { tts?.stop() } catch (_: Exception) {}
        synthesizing = false
        currentId = currentUtteranceBatchId + "-" + (++sequence)
        rerouteWait?.let { mainHandler.removeCallbacks(it) }
        abandonAudioFocus()

        val began = android.os.SystemClock.elapsedRealtime()
        val wait = object : Runnable {
            override fun run() {
                rerouteWait = null
                if (currentChunk == null || onCompleteCallback == null) return
                if (com.jayvis.talk.data.AssistantControl.isOff(context)) {
                    stop()
                    return
                }
                if (BluetoothAudio.connecting && android.os.SystemClock.elapsedRealtime() - began < 4000L) {
                    rerouteWait = this
                    mainHandler.postDelayed(this, 100L)
                    return
                }
                if (BluetoothAudio.connecting) BluetoothAudio.fallbackToPhoneMic("Bluetooth mic did not connect")
                // The fallback above may have scheduled another notification; this run still owns the chunk.
                rerouteWait?.let { mainHandler.removeCallbacks(it) }
                rerouteWait = null
                requestAudioFocus()
                val resumeAt = previousPosition
                previousPosition = 0
                if (resumeAt > 0 && synthesized && speechFile != null) {
                    playSynthesized(resumeAt)
                } else {
                    clearChunkOutput()
                    playChunk(chunk)
                }
            }
        }
        rerouteWait = wait
        mainHandler.post(wait)
    }

    private var previousPosition = 0

    private fun releasePlayer() {
        val mp = player
        player = null
        playerReady = false
        if (mp != null) {
            try { mp.setOnPreparedListener(null); mp.setOnCompletionListener(null); mp.setOnErrorListener(null) } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
    }

    private fun clearChunkOutput() {
        rerouteWait?.let { mainHandler.removeCallbacks(it) }
        rerouteWait = null
        releasePlayer()
        try { speechFile?.delete() } catch (_: Exception) {}
        speechFile = null
        synthesizing = false
        synthesized = false
        currentId = ""
        previousPosition = 0
    }

    private fun handleChunkFinished(utteranceId: String?) {
        if (utteranceId == null || currentId.isEmpty() || utteranceId != currentId) return
        if (com.jayvis.talk.data.AssistantControl.isOff(context)) {
            stop()
            return
        }
        if (synthesizing) {
            synthesizing = false
            val file = speechFile
            if (file != null && file.isFile && file.length() > 44) {
                synthesized = true
                playSynthesized()
            } else fallbackPlayback()
            return
        }
        if (player != null) return
        completeChunk()
    }

    private fun completeChunk() {
        if (pendingChunks.isNotEmpty()) speakNextChunk() else finishBatch()
    }

    private fun handleChunkError(utteranceId: String?) {
        if (utteranceId == null || currentId.isEmpty() || utteranceId != currentId) return
        if (synthesizing) fallbackPlayback() else finishBatch()
    }

    private fun finishBatch() {
        clearChunkOutput()
        currentChunk = null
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
        clearChunkOutput()
        currentChunk = null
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
                volumeRestoredAt = android.os.SystemClock.elapsedRealtime()
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, prev, 0)
        } catch (_: Exception) {
        }
    }

    private fun currentAttributes(): AudioAttributes {
        if (!BluetoothAudio.bluetooth) return alarmAttributes
        return AudioAttributes.Builder()
            .setUsage(
                if (BluetoothAudio.communicationOutput) AudioAttributes.USAGE_VOICE_COMMUNICATION
                else if (Build.VERSION.SDK_INT >= 26) AudioAttributes.USAGE_ASSISTANT else AudioAttributes.USAGE_MEDIA
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private fun requestAudioFocus() {
        try {
            abandonAudioFocus()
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
