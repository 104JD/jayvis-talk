package com.jayvis.talk.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.jayvis.talk.core.AudioVad
import java.util.concurrent.Executors

/** Process-wide single owner of direct microphone recording. */
object DirectAudioController {
    interface Callbacks {
        fun onStarted(description: String)
        fun onLevel(level: Int)
        fun onSpeechStart()
        fun onUtterance(wav: ByteArray)
        fun onTimeout()
        fun onSilentMic()
        fun onError(message: String)
    }

    private class Session {
        @Volatile var cancelled = false
        @Volatile var record: AudioRecord? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "JayvisTalk-AudioRecord")
    }
    private var current: Session? = null
    private val lock = Object()

    fun start(
        context: Context,
        wakeMode: Boolean,
        silenceMs: Long,
        callbacks: Callbacks
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        stop()
        val session = Session()
        current = session
        val app = context.applicationContext
        worker.execute { run(app, session, wakeMode, silenceMs, callbacks) }
    }

    /** Stops capture. The recording thread releases AudioRecord in its finally block. */
    fun stop() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val s = current ?: return
        current = null
        s.cancelled = true
        synchronized(lock) {
            try {
                val r = s.record
                if (r != null && r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop()
            } catch (_: Exception) {
            }
        }
    }

    fun afterRelease(block: () -> Unit) {
        worker.execute { main.post(block) }
    }

    private fun post(s: Session, block: () -> Unit) {
        main.post {
            if (current === s && !s.cancelled) block()
        }
    }

    /** Terminal event: release has already happened before this is posted. */
    private fun finish(s: Session, block: () -> Unit) {
        main.post {
            if (current === s && !s.cancelled) {
                current = null
                block()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun bluetoothConnected(am: AudioManager): Boolean {
        return try {
            var found = am.isBluetoothScoOn
            val bt = setOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                26, // TYPE_BLE_HEADSET
                27  // TYPE_BLE_SPEAKER
            )
            if (am.getDevices(AudioManager.GET_DEVICES_ALL).any { it.type in bt }) found = true
            if (Build.VERSION.SDK_INT >= 31) {
                val comm = am.communicationDevice
                if (comm != null && comm.type in bt) found = true
                if (am.availableCommunicationDevices.any { it.type in bt }) found = true
            }
            found
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun open(am: AudioManager, source: Int, bluetooth: Boolean): AudioRecord? {
        var r: AudioRecord? = null
        try {
            val min = AudioRecord.getMinBufferSize(
                AudioVad.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (min <= 0) return null
            r = AudioRecord(
                source,
                AudioVad.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min * 2, AudioVad.SAMPLE_RATE) // at least 0.5 s of buffer
            )
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                r.release()
                return null
            }
            if (bluetooth) {
                val builtin = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                if (builtin != null) r.setPreferredDevice(builtin)
            }
            synchronized(lock) {
                r.startRecording()
            }
            if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                r.release()
                return null
            }
            return r
        } catch (_: Exception) {
            try { r?.release() } catch (_: Exception) {}
            return null
        }
    }

    private fun release(s: Session) {
        synchronized(lock) {
            val r = s.record
            s.record = null
            if (r != null) {
                try {
                    if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop()
                } catch (_: Exception) {}
                try { r.release() } catch (_: Exception) {}
            }
        }
    }

    private fun run(
        context: Context,
        s: Session,
        wakeMode: Boolean,
        silenceMs: Long,
        cb: Callbacks
    ) {
        if (s.cancelled) return
        var terminal: (() -> Unit)? = null
        try {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw IllegalStateException("Microphone permission missing")
            }
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) } catch (_: Exception) {}
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val bluetooth = bluetoothConnected(am)
            val otherRecording = try { am.activeRecordingConfigurations.isNotEmpty() } catch (_: Exception) { false }

            var source = MediaRecorder.AudioSource.VOICE_RECOGNITION
            var opened = open(am, source, bluetooth)
            if (opened == null && !s.cancelled) {
                source = MediaRecorder.AudioSource.MIC
                opened = open(am, source, bluetooth)
            }
            if (opened == null) throw IllegalStateException("Could not open the phone microphone")
            synchronized(lock) { s.record = opened }
            if (s.cancelled) return

            fun describe(): String {
                val src = if (source == MediaRecorder.AudioSource.VOICE_RECOGNITION) "direct mic" else "direct mic (MIC)"
                return src + (if (bluetooth) ", built-in mic; Bluetooth connected" else "")
            }
            post(s) {
                cb.onStarted(describe() + if (otherRecording) "\nAnother app may already be recording" else "")
            }

            var vad = AudioVad(wakeMode, silenceMs)
            val buffer = ShortArray(320) // 20 ms
            var lastLevelAt = 0L
            var triedFallback = source == MediaRecorder.AudioSource.MIC

            while (!s.cancelled) {
                val r = s.record ?: break
                val n = try {
                    r.read(buffer, 0, buffer.size)
                } catch (e: Exception) {
                    if (s.cancelled) break else throw e
                }
                if (s.cancelled) break

                if (n < 0) {
                    if (!triedFallback) {
                        triedFallback = true
                        release(s)
                        source = MediaRecorder.AudioSource.MIC
                        val fallback = open(am, source, bluetooth)
                            ?: throw IllegalStateException("Microphone read failed (" + n + ")")
                        synchronized(lock) { s.record = fallback }
                        vad = AudioVad(wakeMode, silenceMs)
                        post(s) { cb.onStarted(describe()) }
                        continue
                    }
                    throw IllegalStateException("Microphone read failed (" + n + ")")
                }
                if (n == 0) {
                    Thread.sleep(10)
                    continue
                }

                val event = vad.process(buffer, n)
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastLevelAt >= 80L) {
                    lastLevelAt = now
                    val level = vad.level
                    post(s) { cb.onLevel(level) }
                }

                when (event) {
                    is AudioVad.Event.None -> {}
                    is AudioVad.Event.SpeechStart -> post(s) { cb.onSpeechStart() }
                    is AudioVad.Event.SilentMic -> {
                        if (!triedFallback && !vad.inSpeech) {
                            post(s) { cb.onSilentMic() }
                            // VOICE_RECOGNITION gave nothing usable; try the standard microphone.
                            triedFallback = true
                            release(s)
                            source = MediaRecorder.AudioSource.MIC
                            val fallback = open(am, source, bluetooth)
                            if (fallback != null) {
                                synchronized(lock) { s.record = fallback }
                                post(s) { cb.onStarted(describe()) }
                                continue
                            }
                            post(s) { cb.onSilentMic() }
                            throw IllegalStateException(AudioVad.NO_SOUND_MESSAGE)
                        }
                        post(s) { cb.onSilentMic() }
                    }
                    is AudioVad.Event.Timeout -> {
                        terminal = { cb.onTimeout() }
                        break
                    }
                    is AudioVad.Event.Utterance -> {
                        val wav = event.wav
                        terminal = { cb.onUtterance(wav) }
                        break
                    }
                }
            }
        } catch (e: Exception) {
            if (!s.cancelled) {
                val msg = e.message ?: e.javaClass.simpleName
                terminal = { cb.onError(msg) }
            }
        } finally {
            release(s)
        }
        val done = terminal
        if (done != null && !s.cancelled) finish(s, done)
    }
}
