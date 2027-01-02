package com.jayvis.talk.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import com.jayvis.talk.core.AudioCaptureFormat as F
import com.jayvis.talk.core.AudioResampler
import com.jayvis.talk.core.AudioVad
import com.jayvis.talk.core.FlatAudioMonitor
import com.jayvis.talk.core.WavEncoder
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Process-wide single owner of direct microphone recording.
 * One recorder stays open across wake-word listening, conversation, uploads and speech.
 * Only the capture thread opens and releases AudioRecord; switching a listener never opens another.
 */
object DirectAudioController {
    interface Callbacks {
        fun onStarted(description: String)
        fun onLevel(level: Int)
        fun onSpeechStart()
        fun onUtterance(wav: ByteArray)
        fun onTimeout()
        fun onSilentMic()
        fun onError(message: String)
        fun onLevelStats(description: String) {}
        fun onSilenced(message: String) {}
    }

    data class TestResult(
        val wav: ByteArray,
        val source: String,
        val rate: Int,
        val peak: Int,
        val rms: Int,
        val silenced: String?
    )

    private class Listener(
        val wakeMode: Boolean,
        val silenceMs: Long,
        val cb: Callbacks?,
        val testDone: ((TestResult) -> Unit)? = null,
        val testError: ((String) -> Unit)? = null
    ) {
        var vad = AudioVad(wakeMode, silenceMs)
        fun resetVad() {
            vad = AudioVad(wakeMode, silenceMs)
        }
        val test = ByteArrayOutputStream()
        var testPeak = 0
        var testSum = 0.0
        var testSamples = 0
        var announced = ""
        var levelReported = false
        @Volatile var ended = false
        @Volatile var attachedAt = SystemClock.elapsedRealtime()
    }

    private class Engine(val context: Context) {
        @Volatile var closing = false
        @Volatile var record: AudioRecord? = null
        @Volatile var source = F.VOICE_COMMUNICATION
        @Volatile var rate = 16000
        @Volatile var silenced: String? = null
        @Volatile var probing = false
        var callback: AudioManager.AudioRecordingCallback? = null
        var lastSoundAt = 0L
        var routeRevision = -1
        var bluetoothMic = false
        val effects = mutableListOf<android.media.audiofx.AudioEffect>()
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "JayvisTalk-AudioRecord") }
    @Volatile private var engine: Engine? = null
    @Volatile private var listener: Listener? = null
    private val flat = FlatAudioMonitor()
    private var monitoring = false

    fun start(context: Context, wakeMode: Boolean, silenceMs: Long, callbacks: Callbacks) {
        checkMain()
        attach(context.applicationContext, Listener(wakeMode, silenceMs, callbacks))
    }

    fun test(
        context: Context,
        done: (TestResult) -> Unit,
        error: (String) -> Unit
    ) {
        checkMain()
        val e = engine?.takeIf { !it.closing }
        val l = Listener(false, 3000L, null, done, error)
        attach(context.applicationContext, l, testOnly = true)
        if (e == null) {
            // The new engine opens the saved source without probing, so the test uses the current source.
        }
    }

    @Volatile private var blocked = false
    private var listeningWakeLock: android.os.PowerManager.WakeLock? = null

    /** Held only while a listener is actively using the microphone. */
    private fun syncListeningWakeLock() {
        try {
            val l = listener
            val wanted = !blocked && engine != null && l != null && !l.ended
            if (wanted) {
                if (listeningWakeLock == null) {
                    val pm = eContextPower() ?: return
                    listeningWakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "JayvisTalk:Listening").apply {
                        setReferenceCounted(false)
                    }
                }
                listeningWakeLock?.let { if (!it.isHeld) it.acquire() }
            } else {
                listeningWakeLock?.let { if (it.isHeld) it.release() }
            }
        } catch (_: Exception) {}
    }

    private fun eContextPower(): android.os.PowerManager? =
        engine?.context?.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager

    fun block() {
        checkMain()
        blocked = true
        cancelAndClose()
    }

    fun unblock() {
        checkMain()
        blocked = false
    }

    private fun cancelAndClose() {
        testActive = false
        listener?.ended = true
        listener = null
        shutdownEngine()
        flat.reset()
        syncListeningWakeLock()
    }

    /** Interrupt a blocking read so the same capture thread can reopen on the new route. */
    fun audioRouteChanged() {
        checkMain()
        val e = engine ?: return
        synchronized(lock) {
            if (!e.closing && e.routeRevision != BluetoothAudio.revision && e.record != null) {
                try { e.record?.stop() } catch (_: Exception) {}
            }
        }
    }

    private fun attach(context: Context, l: Listener, testOnly: Boolean = false) {
        if (blocked) return
        val previous = listener
        previous?.ended = true
        val now = SystemClock.elapsedRealtime()
        if (previous == null && now - detachedAt > 1500L) {
            // Time spent speaking or uploading must not count as microphone silence.
            flat.pause(now)
        }
        listener = l
        val e = engine
        if (e == null || e.closing) {
            val next = Engine(context)
            engine = next
            worker.execute { run(next, testOnly) }
        }
        syncListeningWakeLock()
        if (!monitoring) {
            monitoring = true
            main.postDelayed(monitor, 500L)
        }
    }

    /** Detach the current listener but keep the single recorder open for the next listening turn. */
    fun stop() {
        checkMain()
        val l = listener ?: return
        // A service transition must not cancel an explicit microphone test.
        if (l.testDone != null && testActive) return
        l.ended = true
        listener = null
        detachedAt = SystemClock.elapsedRealtime()
        syncListeningWakeLock()
    }

    /** Fully release the microphone (idle, service destruction, or optional Google speech). */
    fun close() {
        checkMain()
        val l = listener
        if (l?.testDone != null && testActive) return
        l?.ended = true
        listener = null
        shutdownEngine()
        flat.reset()
        syncListeningWakeLock()
    }

    @Volatile private var testActive = false

    fun beginTest(
        context: Context,
        done: (TestResult) -> Unit,
        error: (String) -> Unit
    ) {
        checkMain()
        testActive = false
        stop()
        testActive = true
        test(context, done, error)
    }

    fun endTest() {
        checkMain()
        testActive = false
        listener?.ended = true
        listener = null
    }

    private fun shutdownEngine() {
        val e = engine ?: return
        engine = null
        e.closing = true
        synchronized(lock) {
            try {
                val r = e.record
                if (r != null && r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop()
            } catch (_: Exception) {
            }
        }
    }

    fun afterRelease(block: () -> Unit) {
        worker.execute {
            main.post(block)
        }
    }

    private var detachedAt = 0L

    private fun checkMain() {
        check(Looper.myLooper() == Looper.getMainLooper())
    }

    private fun post(l: Listener, block: () -> Unit) {
        main.post {
            if (listener === l && !l.ended) block()
        }
    }

    private fun finish(l: Listener, block: () -> Unit) {
        main.post {
            if (listener === l && !l.ended) {
                l.ended = true
                listener = null
                detachedAt = SystemClock.elapsedRealtime()
                syncListeningWakeLock()
                block()
            }
        }
    }

    private val monitor = object : Runnable {
        override fun run() {
            syncListeningWakeLock()
            val e = engine
            val l = listener
            if (e == null) {
                monitoring = false
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (l == null && detachedAt > 0 && now - detachedAt > 1500L) flat.pause(now)
            if (l != null && !l.ended && l.cb != null) {
                flat.startIfNeeded(now)
                if (flat.shouldReport(now)) {
                    val silenced = e.silenced
                    if (silenced != null) l.cb.onSilenced(silenced)
                    l.cb.onSilentMic()
                }
            }
            main.postDelayed(this, if (l?.wakeMode == true) 1000L else 250L)
        }
    }

    @Suppress("DEPRECATION")
    private fun bluetoothConnected(am: AudioManager): Boolean = try {
        val bt = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            26, 27
        )
        var found = am.isBluetoothScoOn ||
            am.getDevices(AudioManager.GET_DEVICES_ALL).any { it.type in bt }
        if (Build.VERSION.SDK_INT >= 31) {
            val comm = am.communicationDevice
            if (comm != null && comm.type in bt) found = true
            if (am.availableCommunicationDevices.any { it.type in bt }) found = true
        }
        found
    } catch (_: Exception) {
        false
    }

    @SuppressLint("MissingPermission")
    private fun open(e: Engine, am: AudioManager, source: Int, preferredRate: Int?, bluetooth: Boolean): Boolean {
        val rates = (listOfNotNull(preferredRate) + F.RATES).distinct().filter { it in F.RATES }
        for (rate in rates) {
            if (e.closing) return false
            var r: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) continue
                r = AudioRecord(
                    source,
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(min * 2, rate) // half a second of 16-bit mono
                )
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    r.release()
                    continue
                }
                if (bluetooth) {
                    val preferred = BluetoothAudio.inputDevice(am, e.bluetoothMic)
                    if (preferred != null) r.setPreferredDevice(preferred)
                }
                attachEffects(e, r.audioSessionId)
                synchronized(lock) {
                    if (e.closing) {
                        releaseEffects(e)
                        r.release()
                        return false
                    }
                    r.startRecording()
                    if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        e.record = r
                        e.source = source
                        e.rate = rate
                        e.silenced = null
                        return true
                    }
                }
                releaseEffects(e)
                r.release()
            } catch (_: Exception) {
                releaseEffects(e)
                try { r?.release() } catch (_: Exception) {}
            }
        }
        return false
    }

    private fun attachEffects(e: Engine, session: Int) {
        releaseEffects(e)
        val names = mutableListOf<String>()
        fun add(name: String, create: () -> android.media.audiofx.AudioEffect?) {
            try {
                create()?.let { effect ->
                    e.effects.add(effect)
                    effect.enabled = true
                    names.add(name)
                }
            } catch (_: Exception) {}
        }
        add("noise reduction") {
            if (android.media.audiofx.NoiseSuppressor.isAvailable()) android.media.audiofx.NoiseSuppressor.create(session) else null
        }
        add("echo cancellation") {
            if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) android.media.audiofx.AcousticEchoCanceler.create(session) else null
        }
        add("gain control") {
            if (android.media.audiofx.AutomaticGainControl.isAvailable()) android.media.audiofx.AutomaticGainControl.create(session) else null
        }
        activeEffects = names.joinToString(", ")
    }

    @Volatile var activeEffects = ""
        private set

    private fun releaseEffects(e: Engine) {
        for (effect in e.effects) {
            try { effect.release() } catch (_: Exception) {}
        }
        e.effects.clear()
    }

    private fun release(e: Engine) {
        synchronized(lock) {
            releaseEffects(e)
            val r = e.record
            e.record = null
            if (r != null) {
                try {
                    if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop()
                } catch (_: Exception) {}
                try { r.release() } catch (_: Exception) {}
            }
        }
    }

    private fun inspect(e: Engine, am: AudioManager, configs: List<AudioRecordingConfiguration>? = null) {
        if (Build.VERSION.SDK_INT < 29 || e.closing) return
        try {
            val r = e.record ?: return
            val all = configs ?: am.activeRecordingConfigurations
            val id = r.audioSessionId
            val own = all.firstOrNull { it.clientAudioSessionId == id } ?: r.activeRecordingConfiguration
            val isSilenced = own?.isClientSilenced == true
            val message = if (isSilenced) {
                val others = all.filter { it.clientAudioSessionId != id }
                buildString {
                    append(SILENCED_MESSAGE)
                    if (others.isNotEmpty()) {
                        append(" (other recording: ")
                        append(others.joinToString(", ") { c ->
                            F.name(c.clientAudioSource) +
                                (c.audioDevice?.let { " / " + it.productName.toString() } ?: "")
                        })
                        append(")")
                    } else {
                        append(" (Android did not report another recording; microphone access may also be restricted)")
                    }
                }
            } else null

            val previous = e.silenced
            e.silenced = message
            if (message != null && message != previous) {
                main.post {
                    if (engine === e) {
                        val l = listener
                        if (l != null && !l.ended) l.cb?.onSilenced(message)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun run(e: Engine, testOnly: Boolean) {
        val context = e.context
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val prefs = context.getSharedPreferences("jayvis_audio_capture", Context.MODE_PRIVATE)
        try {
            if (e.closing) return
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw IllegalStateException("Microphone permission missing")
            }
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) } catch (_: Exception) {}
            val saved = prefs.getInt("source", -1).takeIf { it in F.SOURCES }
            val savedRate = prefs.getInt("rate", 16000)

            fun chooseRoute() {
                val waitUntil = SystemClock.elapsedRealtime() + 4000L
                while (BluetoothAudio.connecting && !e.closing && SystemClock.elapsedRealtime() < waitUntil) {
                    Thread.sleep(50)
                }
                e.routeRevision = BluetoothAudio.revision
                e.bluetoothMic = BluetoothAudio.useBluetoothMic
            }
            fun initialOrder(): List<Int> =
                if (e.bluetoothMic) listOf(F.VOICE_COMMUNICATION, F.MIC, F.VOICE_RECOGNITION)
                else F.order(prefs.getInt("source", -1).takeIf { it in F.SOURCES })

            chooseRoute()
            var order = initialOrder()
            var index = -1

            fun nextSource(): Boolean {
                release(e)
                while (++index < order.size && !e.closing) {
                    val s = order[index]
                    val rate = if (e.bluetoothMic) 16000 else if (s == saved) savedRate else null
                    if (open(e, am, s, rate, BluetoothAudio.bluetooth)) return true
                }
                return false
            }

            if (!nextSource()) {
                if (e.closing) return
                var recovered = false
                if (e.bluetoothMic) {
                    BluetoothAudio.fallbackToPhoneMic("Bluetooth mic unavailable")
                    chooseRoute()
                    order = initialOrder()
                    index = -1
                    recovered = nextSource()
                }
                if (!recovered) throw IllegalStateException("Could not open the phone microphone")
            }

            if (Build.VERSION.SDK_INT >= 29) {
                val cb = object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                        inspect(e, am, configs)
                    }
                }
                e.callback = cb
                am.registerAudioRecordingCallback(cb, main)
            }

            var probing = !testOnly && !e.bluetoothMic
            e.probing = probing
            var probeStarted = SystemClock.elapsedRealtime()
            var probePeak = 0
            var exhausted = false
            var resampler = AudioResampler(e.rate)
            var input = ShortArray(e.rate / 50)
            val converted = ShortArray(320)
            var convertedCount = 0
            var lastStats = 0L
            var lastInspect = 0L
            var windowPeak = 0
            var silentSince = SystemClock.elapsedRealtime()
            var active: Listener? = null
            var bluetoothSilentSince = SystemClock.elapsedRealtime()

            fun descriptor(): String {
                val actual = if (Build.VERSION.SDK_INT >= 24) try { e.record?.routedDevice } catch (_: Exception) { null } else null
                val route = if (actual != null) {
                    if (BluetoothAudio.isBluetooth(actual.type)) "Bluetooth mic" else "phone mic"
                } else if (e.bluetoothMic) "Bluetooth mic" else "phone mic"
                return F.label(e.source, e.rate, windowPeak) + " • " + route
            }

            fun reopenRoute(): Boolean {
                release(e)
                AudioVad.resetNoiseFloor()
                chooseRoute()
                order = initialOrder()
                index = -1
                if (!nextSource()) {
                    if (e.closing) return false
                    if (e.bluetoothMic) {
                        BluetoothAudio.fallbackToPhoneMic("Bluetooth mic unavailable")
                        chooseRoute()
                        order = initialOrder()
                        index = -1
                        if (nextSource()) {
                            // Continue with the built-in microphone.
                        } else throw IllegalStateException("Could not open the phone microphone")
                    } else throw IllegalStateException("Could not open the phone microphone")
                }
                probing = !e.bluetoothMic && !testOnly
                e.probing = probing
                exhausted = false
                resampler = AudioResampler(e.rate)
                input = ShortArray(e.rate / 50)
                convertedCount = 0
                probeStarted = SystemClock.elapsedRealtime()
                probePeak = 0
                windowPeak = 0
                silentSince = SystemClock.elapsedRealtime()
                bluetoothSilentSince = silentSince
                val l = listener
                if (l != null && !l.ended) {
                    l.announced = ""
                    l.resetVad()
                    if (l.testDone != null) {
                        l.test.reset()
                        l.testPeak = 0
                        l.testSum = 0.0
                        l.testSamples = 0
                    }
                }
                main.post { if (engine === e) flat.reset() }
                return true
            }

            fun remember() {
                if (e.bluetoothMic) return
                if (prefs.getInt("source", -1) != e.source || prefs.getInt("rate", 0) != e.rate) {
                    prefs.edit().putInt("source", e.source).putInt("rate", e.rate).apply()
                }
            }

            fun switchSource(): Boolean {

                if (!nextSource()) {
                    if (e.closing) return false
                    // All candidates failed to open or were silent. Keep one recorder open.
                    exhausted = true
                    probing = false
                    order = initialOrder()
                    // nextSource releases the existing recorder first.
                    index = -1
                    if (!nextSource()) throw IllegalStateException("Could not open the phone microphone")
                }
                resampler = AudioResampler(e.rate)
                input = ShortArray(e.rate / 50)
                convertedCount = 0
                probeStarted = SystemClock.elapsedRealtime()
                probePeak = 0
                windowPeak = 0
                silentSince = SystemClock.elapsedRealtime()
                return true
            }

            while (!e.closing) {
                if (e.routeRevision != BluetoothAudio.revision) {
                    if (!reopenRoute()) break
                    continue
                }
                val r = e.record ?: break
                // Fill a 20 ms frame using blocking reads.
                var filled = 0
                var readError = 0
                while (filled < input.size && !e.closing) {
                    val n = r.read(input, filled, input.size - filled, AudioRecord.READ_BLOCKING)
                    if (n < 0) {
                        readError = n
                        break
                    }
                    if (n == 0) {
                        Thread.sleep(5)
                        val now = SystemClock.elapsedRealtime()
                        if (now - probeStarted > 10000L && probing) break
                        // Let diagnostics and source fallback run even if the device returns no data.
                        break
                    }
                    filled += n
                }
                if (e.closing) break
                if (e.routeRevision != BluetoothAudio.revision) continue
                val now = SystemClock.elapsedRealtime()

                if (readError != 0 && e.bluetoothMic) {
                    BluetoothAudio.fallbackToPhoneMic("Bluetooth mic unavailable")
                    continue
                }

                if (readError != 0) {
                    if (listener?.testDone != null) throw IllegalStateException("Microphone read failed (" + readError + ")")
                    if (!probing) {
                        probing = true
                    }
                    if (exhausted || index >= order.size - 1) {
                        throw IllegalStateException("Microphone read failed (" + readError + ")")
                    }
                    switchSource()
                    continue
                }

                if (now - lastInspect >= (if (listener?.wakeMode == true) 2000L else 500L)) {
                    lastInspect = now
                    inspect(e, am)
                }

                val peak = F.peak(input, filled)
                windowPeak = maxOf(windowPeak, peak)
                if (peak >= F.MIN_PEAK && e.silenced == null) {
                    silentSince = now
                    if (now - e.lastSoundAt >= 100L) {
                        e.lastSoundAt = now
                        main.post { if (engine === e) flat.sound(now) }
                    }
                }

                val l = listener
                if (l !== active) {
                    active = l
                    convertedCount = 0
                    // Only measure silence during an active listening turn, not while Jayvis speaks.
                    bluetoothSilentSince = now
                }

                if (e.bluetoothMic) {
                    if (l == null || l.ended || peak >= F.MIN_PEAK) {
                        bluetoothSilentSince = now
                    } else if (now - bluetoothSilentSince >= 3000L) {
                        BluetoothAudio.fallbackToPhoneMic("Bluetooth mic silent")
                        continue
                    }
                }

                if (l?.testDone != null) {
                    // Record exactly the currently selected source for three seconds.
                    var remaining = AudioVad.SAMPLE_RATE * 3 - l.testSamples
                    val out = resampler.convert(input, filled)
                    if (remaining > out.size) remaining = out.size
                    for (i in 0 until remaining) {
                        val v = out[i].toInt()
                        l.test.write(v and 0xff)
                        l.test.write((v shr 8) and 0xff)
                    }
                    l.testSamples += remaining
                    l.testPeak = maxOf(l.testPeak, peak)
                    for (i in 0 until remaining) {
                        val v = out[i].toDouble()
                        l.testSum += v * v
                    }
                    val level = AudioVad.levelOf(F.rms(input, filled))
                    if (now - lastStats >= 80L) {
                        lastStats = now
                        main.post { JayvisRuntimeBus.updateLevel(level) }
                    }
                    if (l.testSamples >= AudioVad.SAMPLE_RATE * 3) {
                        val rms = kotlin.math.sqrt(l.testSum / l.testSamples).toInt()
                        val result = TestResult(
                            WavEncoder.encode(l.test.toByteArray()),
                            F.name(e.source), e.rate, l.testPeak, rms, e.silenced
                        )
                        finish(l) { l.testDone.invoke(result) }
                    }
                    continue
                }

                if (probing) {
                    probePeak = maxOf(probePeak, peak)
                    if (now - probeStarted >= F.PROBE_MS) {
                        if (probePeak >= F.MIN_PEAK && e.silenced == null) {
                            probing = false
                            remember()
                        } else if (index < order.size - 1) {
                            switchSource()
                            e.probing = probing
                            continue
                        } else {
                            probing = false
                            exhausted = true
                            if (saved != null) prefs.edit().remove("source").remove("rate").apply()
                        }
                    }
                } else if (peak >= F.MIN_PEAK && e.silenced == null) {
                    if (exhausted || prefs.getInt("source", -1) != e.source) {
                        remember()
                        exhausted = false
                    }
                } else if (!e.bluetoothMic && !exhausted && l != null && now - silentSince >= 4000L) {
                    // The previously working source stopped delivering sound. Try the other sources once.
                    val current = e.source
                    order = listOf(current) + F.SOURCES.filter { it != current }
                    index = 0
                    probing = true
                    switchSource()
                    e.probing = probing
                    continue
                }
                e.probing = probing

                if (l == null || l.ended) continue

                val sourceKey = F.name(e.source) + ":" + e.rate + ":" + e.routeRevision
                if (l.announced != sourceKey) {
                    l.announced = sourceKey
                    val desc = descriptor()
                    post(l) {
                        l.cb?.onStarted(desc)
                        e.silenced?.let { l.cb?.onSilenced(it) }
                    }
                }

                val out = resampler.convert(input, filled)
                var terminal = false
                for (sample in out) {
                    converted[convertedCount++] = sample
                    if (convertedCount < converted.size) continue
                    convertedCount = 0
                    if (l.ended) break
                    when (val event = l.vad.process(converted, converted.size)) {
                        is AudioVad.Event.None -> {}
                        // The controller's wall-clock monitor reports silence across all sources.
                        is AudioVad.Event.SilentMic -> {}
                        is AudioVad.Event.SpeechStart -> post(l) { l.cb?.onSpeechStart() }
                        is AudioVad.Event.Timeout -> {
                            if (probing) {
                                l.vad.extendSilence()
                            } else {
                            l.ended = true
                            terminal = true
                            finishEnded(l) { l.cb?.onTimeout() }
                            }
                        }
                        is AudioVad.Event.Utterance -> {
                            l.ended = true
                            terminal = true
                            val wav = event.wav
                            finishEnded(l) { l.cb?.onUtterance(wav) }
                        }
                    }
                    if (terminal) break
                }

                if (!terminal && now - lastStats >= (if (l.wakeMode) 500L else 80L)) {
                    lastStats = now
                    val level = AudioVad.levelOf(F.rms(input, filled))
                    val interactive = (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
                    if (!l.wakeMode || interactive || level > 0) {
                        post(l) {
                            if (!l.wakeMode || interactive) JayvisRuntimeBus.updateLevel(level)
                            else if (level > 0 && !l.levelReported) {
                                l.levelReported = true
                                l.cb?.onLevel(level)
                            }
                        }
                    }
                }
                if (now - lastDescribe >= 500L) {
                    lastDescribe = now
                    val d = descriptor()
                    post(l) { l.cb?.onLevelStats(d) }
                    windowPeak = 0
                }
            }
        } catch (ex: Exception) {
            release(e)
            if (!e.closing) {
                val msg = ex.message ?: ex.javaClass.simpleName
                main.post {
                    if (engine === e) {
                        engine = null
                        e.closing = true
                        val l = listener
                        listener = null
                        if (l != null) {
                            l.ended = true
                            if (l.testError != null) l.testError.invoke(msg) else l.cb?.onError(msg)
                        }
                    }
                }
            }
        } finally {
            // Release before any queued error callback can be observed by another recorder.
            release(e)
            if (Build.VERSION.SDK_INT >= 29) {
                try { e.callback?.let { am.unregisterAudioRecordingCallback(it) } } catch (_: Exception) {}
            }
            e.closing = true
        }
    }

    private var lastDescribe = 0L

    private fun finishEnded(l: Listener, block: () -> Unit) {
        main.post {
            if (listener === l) {
                listener = null
                detachedAt = SystemClock.elapsedRealtime()
                syncListeningWakeLock()
                block()
            }
        }
    }

    const val SILENCED_MESSAGE = "Mic silenced by Android: another app has priority"
}
