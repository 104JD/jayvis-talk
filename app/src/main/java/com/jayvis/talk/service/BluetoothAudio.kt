package com.jayvis.talk.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat

/** One audio route shared by the recorder and speech output. */
@Suppress("DEPRECATION")
object BluetoothAudio {
    private val main = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private var am: AudioManager? = null
    private var active = false

    @Volatile var revision = 0
        private set
    @Volatile var bluetooth = false
        private set
    @Volatile var useBluetoothMic = false
        private set
    @Volatile var communicationOutput = false
        private set
    @Volatile var connecting = false
        private set
    @Volatile var description = "Audio: phone speaker / phone mic"
        private set

    var onChanged: (() -> Unit)? = null

    private var deviceKey = ""
    private var deviceName = ""
    private var fallback = false
    private var routeOwned = false
    private var changedMode = false
    private var legacySco = false
    private var scoConnected = false
    private var connectStarted = 0L

    fun isBluetooth(type: Int): Boolean = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == 26 || type == 27

    private fun isDuplex(type: Int) = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == 26

    private val delayedRefresh = Runnable { refresh() }

    private val devicesCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = schedule()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = schedule()
    }

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (!intent.isInitialStickyBroadcastSafe(intent)) return
            synchronized(this@BluetoothAudio) {
                if (!active || !legacySco) return
                when (intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)) {
                    AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                        scoConnected = true
                        try { am?.isBluetoothScoOn = true } catch (_: Exception) {}
                        if (connecting) {
                            connecting = false
                            updateDescription()
                            notifyChanged(inputChanged = true)
                        }
                    }
                    AudioManager.SCO_AUDIO_STATE_ERROR -> {
                        if (useBluetoothMic) fallbackToPhoneMic("Bluetooth mic unavailable")
                    }
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                        if (scoConnected) {
                            scoConnected = false
                            refresh()
                            if (active && bluetooth && useBluetoothMic) {
                                fallbackToPhoneMic("Bluetooth mic unavailable")
                            }
                        }
                    }
                }
            }
        }
    }

    // Ignore the stale sticky state delivered when the receiver is first registered.
    private fun Intent.isInitialStickyBroadcastSafe(intent: Intent): Boolean =
        !(scoReceiver.isInitialStickyBroadcast && intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) != AudioManager.SCO_AUDIO_STATE_CONNECTED)

    private fun schedule() {
        main.removeCallbacks(delayedRefresh)
        main.postDelayed(delayedRefresh, 400L)
    }

    @Synchronized
    fun start(c: Context) {
        if (active) {
            refresh()
            return
        }
        val app = c.applicationContext
        context = app
        am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        active = true
        try {
            am?.registerAudioDeviceCallback(devicesCallback, main)
            ContextCompat.registerReceiver(
                app, scoReceiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Exception) {}
        refresh()
        main.removeCallbacks(poll)
        main.postDelayed(poll, 500L)
    }

    private val poll = object : Runnable {
        override fun run() {
            synchronized(this@BluetoothAudio) {
                if (!active) return
                if (connecting) checkConnection() else refresh()
            }
            main.postDelayed(this, if (connecting) 500L else 5000L)
        }
    }

    private fun name(d: AudioDeviceInfo): String =
        try { d.productName?.toString()?.trim().orEmpty().ifBlank { "Bluetooth" } } catch (_: Exception) { "Bluetooth" }

    @Synchronized
    fun refresh() {
        if (!active) return
        val manager = am ?: return
        try {
            val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
            val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
            val comm = if (Build.VERSION.SDK_INT >= 31)
                manager.availableCommunicationDevices.filter { isDuplex(it.type) }
            else emptyList()

            val btOut = outputs.filter { isBluetooth(it.type) }
            val duplex: AudioDeviceInfo? = when {
                Build.VERSION.SDK_INT >= 31 -> comm.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } ?: comm.firstOrNull()
                else -> outputs.firstOrNull { isDuplex(it.type) } ?: inputs.firstOrNull { isDuplex(it.type) }
            }
            val chosen = duplex ?: btOut.firstOrNull()

            if (chosen == null) {
                if (bluetooth) {
                    clearRoute()
                    bluetooth = false
                    deviceKey = ""
                    deviceName = ""
                    fallback = false
                    updateDescription()
                    notifyChanged(true)
                }
                return
            }

            // Prefer a stable name because switching SCO can add or remove individual device entries.
            val existingStillPresent = deviceKey.isNotEmpty() &&
                (btOut + inputs.filter { isBluetooth(it.type) } + comm).any { name(it) == deviceKey }
            if (bluetooth && existingStillPresent) {
                // Restore the route if Android or another app changed it during the session.
                if (useBluetoothMic && routeOwned && !connecting && duplex != null) {
                    val lost = if (Build.VERSION.SDK_INT >= 31) {
                        val current = manager.communicationDevice
                        current == null || !isDuplex(current.type)
                    } else false
                    if (lost && manager.mode != AudioManager.MODE_IN_CALL && manager.mode != AudioManager.MODE_RINGTONE) {
                        clearRoute()
                        connectDuplex(duplex)
                        notifyChanged(true)
                        return
                    }
                }
                if (fallback && !routeOwned && !connecting && retryAfterCall &&
                    manager.mode == AudioManager.MODE_NORMAL && duplex != null) {
                    retryAfterCall = false
                    fallback = false
                    connectDuplex(duplex)
                    notifyChanged(true)
                    return
                }
                if (!useBluetoothMic && !fallback && duplex != null && name(duplex) == deviceKey) {
                    connectDuplex(duplex)
                    notifyChanged(true)
                } else if (useBluetoothMic && duplex == null && Build.VERSION.SDK_INT >= 31 && !connecting) {
                    fallbackToPhoneMic("Bluetooth mic unavailable")
                }
                return
            }

            if (bluetooth) clearRoute()
            bluetooth = true
            fallback = false
            deviceName = name(chosen)
            deviceKey = deviceName
            if (duplex != null) connectDuplex(duplex)
            updateDescription()
            notifyChanged(true)
        } catch (_: Exception) {
        }
    }

    private fun connectDuplex(device: AudioDeviceInfo) {
        val manager = am ?: return
        try {
            val mode = manager.mode
            if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) {
                retryAfterCall = true
                fallback = true
                updateDescription()
                return
            }
            if (mode == AudioManager.MODE_NORMAL) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                changedMode = true
            }
            connectStarted = SystemClock.elapsedRealtime()
            if (Build.VERSION.SDK_INT >= 31) {
                if (!manager.setCommunicationDevice(device)) {
                    throw IllegalStateException("Bluetooth communication route rejected")
                }
                routeOwned = true
            } else {
                legacySco = true
                routeOwned = true
                manager.startBluetoothSco()
                manager.isBluetoothScoOn = true
            }
            useBluetoothMic = true
            communicationOutput = true
            connecting = true
            updateDescription()
            main.removeCallbacks(poll)
            main.postDelayed(poll, 500L)
        } catch (_: Exception) {
            clearRoute()
            fallback = true
            updateDescription()
        }
    }

    private fun checkConnection() {
        val manager = am ?: return
        val ready = try {
            if (Build.VERSION.SDK_INT >= 31) {
                val d = manager.communicationDevice
                d != null && isDuplex(d.type)
            } else {
                scoConnected || (SystemClock.elapsedRealtime() - connectStarted >= 1200L && manager.isBluetoothScoOn)
            }
        } catch (_: Exception) { false }

        if (ready) {
            connecting = false
            updateDescription()
            notifyChanged(true)
        } else if (SystemClock.elapsedRealtime() - connectStarted >= 3500L) {
            fallbackToPhoneMic("Bluetooth mic did not connect")
        }
    }

    /** Use the phone microphone while continuing to speak through Bluetooth. */
    @Synchronized
    fun fallbackToPhoneMic(reason: String = "Bluetooth mic silent") {
        if (!active || !bluetooth || (!useBluetoothMic && !connecting)) return
        fallback = true
        val hasA2dp = try {
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && isBluetooth(it.type)
            } == true
        } catch (_: Exception) { false }

        if (hasA2dp) {
            clearRoute()
        } else {
            // SCO-only device: retain the communication route so speech still reaches Bluetooth.
            useBluetoothMic = false
            connecting = false
        }
        fallback = true
        fallbackReason = reason
        updateDescription()
        notifyChanged(true)
    }

    private var fallbackReason = ""
    private var retryAfterCall = false

    private fun clearRoute() {
        val manager = am
        try {
            if (routeOwned && manager != null) {
                if (Build.VERSION.SDK_INT >= 31) manager.clearCommunicationDevice()
                else {
                    manager.isBluetoothScoOn = false
                    manager.stopBluetoothSco()
                }
            }
        } catch (_: Exception) {}
        try {
            if (changedMode && manager != null && manager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                manager.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {}
        routeOwned = false
        changedMode = false
        legacySco = false
        scoConnected = false
        useBluetoothMic = false
        communicationOutput = false
        connecting = false
    }

    private fun updateDescription() {
        description = when {
            !bluetooth -> "Audio: phone speaker / phone mic"
            connecting -> "Audio: connecting to Bluetooth " + deviceName
            useBluetoothMic -> "Audio: Bluetooth " + deviceName + " output / Bluetooth mic"
            fallback -> "Audio: Bluetooth " + deviceName + " output / phone mic (" + fallbackReason.ifBlank { "Bluetooth mic unavailable" } + ")"
            else -> "Audio: Bluetooth " + deviceName + " output / phone mic"
        }
    }

    private fun notifyChanged(inputChanged: Boolean) {
        if (inputChanged) revision++
        main.post {
            if (active) {
                DirectAudioController.audioRouteChanged()
                onChanged?.invoke()
            }
        }
    }

    fun inputDevice(manager: AudioManager, bluetoothInput: Boolean): AudioDeviceInfo? = try {
        val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        if (bluetoothInput) {
            inputs.firstOrNull { isDuplex(it.type) && name(it) == deviceKey }
                ?: inputs.firstOrNull { isDuplex(it.type) }
        } else {
            inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        }
    } catch (_: Exception) { null }

    fun phoneSpeaker(): AudioDeviceInfo? = try {
        val all = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.toList().orEmpty()
        // Preserve wired or USB headphones if those are connected.
        val wired = all.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        if (wired) null else all.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    } catch (_: Exception) { null }

    fun outputDevice(): AudioDeviceInfo? {
        if (!bluetooth) return null
        return try {
            val all = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.toList().orEmpty()
            if (communicationOutput)
                all.firstOrNull { isDuplex(it.type) }
                    ?: all.firstOrNull { isBluetooth(it.type) }
            else
                all.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                    ?: all.firstOrNull { isBluetooth(it.type) }
        } catch (_: Exception) { null }
    }

    @Synchronized
    fun stop() {
        if (!active) return
        active = false
        main.removeCallbacks(delayedRefresh)
        main.removeCallbacks(poll)
        try { am?.unregisterAudioDeviceCallback(devicesCallback) } catch (_: Exception) {}
        try { context?.unregisterReceiver(scoReceiver) } catch (_: Exception) {}
        clearRoute()
        bluetooth = false
        fallback = false
        deviceKey = ""
        deviceName = ""
        revision++
        updateDescription()
        onChanged = null
    }
}
