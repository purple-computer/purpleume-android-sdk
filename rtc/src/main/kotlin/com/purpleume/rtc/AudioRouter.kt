package com.purpleume.rtc

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Call audio routing: speaker, earpiece, wired headset, Bluetooth headset.
 *
 * A [Room] creates and drives one unless [AudioOptions.manageAudio] is `false`
 * ([Room.audio]); you can also construct one yourself.
 *
 * While started it holds audio focus (voice communication), puts the device in
 * `MODE_IN_COMMUNICATION` (which is what enables the platform echo canceller) and applies
 * this rule whenever devices come and go:
 *
 * 1. the route chosen with [setRoute], while that device is connected;
 * 2. otherwise a Bluetooth headset, then a wired headset;
 * 3. otherwise the default route (speaker unless configured otherwise).
 *
 * [stop] restores the previous mode and speaker state. Audio focus loss (an incoming phone
 * call) is not acted on: the platform ducks or pauses call audio by itself.
 */
class AudioRouter(context: Context, private val defaultRoute: AudioRoute = AudioRoute.SPEAKER) {
    private val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())

    private val _route = MutableStateFlow(defaultRoute)
    private val _available = MutableStateFlow(setOf(AudioRoute.SPEAKER))

    /** The route in use. */
    val route: StateFlow<AudioRoute> = _route.asStateFlow()

    /** Routes that can be selected right now. */
    val availableRoutes: StateFlow<Set<AudioRoute>> = _available.asStateFlow()

    private var started = false
    private var chosen: AudioRoute? = null
    private var savedMode = AudioManager.MODE_NORMAL
    private var savedSpeaker = false
    private var scoOn = false
    private var focusRequest: AudioFocusRequest? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = update()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = update()
    }

    /** Take over the audio session. Idempotent. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        savedMode = am.mode
        @Suppress("DEPRECATION")
        savedSpeaker = am.isSpeakerphoneOn
        requestFocus()
        runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
        am.registerAudioDeviceCallback(deviceCallback, main)
        update()
    }

    /** Give the audio session back. Idempotent. */
    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        runCatching { am.unregisterAudioDeviceCallback(deviceCallback) }
        if (Build.VERSION.SDK_INT >= 31) {
            runCatching { am.clearCommunicationDevice() }
        } else {
            stopSco()
            @Suppress("DEPRECATION")
            runCatching { am.isSpeakerphoneOn = savedSpeaker }
        }
        runCatching { am.mode = savedMode }
        abandonFocus()
    }

    /**
     * Choose a route, or `null` to return to automatic selection. A route that is not in
     * [availableRoutes] is remembered and applied when its device connects.
     */
    @Synchronized
    fun setRoute(route: AudioRoute?) {
        chosen = route
        if (started) update()
    }

    @Synchronized
    private fun update() {
        if (!started) return
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
        val available = LinkedHashSet<AudioRoute>()
        available.add(AudioRoute.SPEAKER)
        for (d in outputs) routeOf(d.type)?.let { available.add(it) }
        _available.value = available

        val target = chosen?.takeIf { it in available }
            ?: listOf(AudioRoute.BLUETOOTH, AudioRoute.WIRED_HEADSET).firstOrNull { it in available }
            ?: defaultRoute.takeIf { it in available }
            ?: AudioRoute.SPEAKER
        apply(target)
        _route.value = target
    }

    private fun routeOf(type: Int): AudioRoute? = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRoute.EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute.SPEAKER
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> AudioRoute.WIRED_HEADSET
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioRoute.BLUETOOTH
        else -> null
    }

    private fun apply(target: AudioRoute) {
        if (Build.VERSION.SDK_INT >= 31) {
            val device = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList()).firstOrNull { routeOf(it.type) == target }
            runCatching { if (device != null) am.setCommunicationDevice(device) else am.clearCommunicationDevice() }
            return
        }
        @Suppress("DEPRECATION")
        runCatching {
            if (target == AudioRoute.BLUETOOTH) {
                am.isSpeakerphoneOn = false
                if (!scoOn) {
                    scoOn = true
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                }
            } else {
                stopSco()
                // A wired headset takes the audio by itself once the speaker is off.
                am.isSpeakerphoneOn = target == AudioRoute.SPEAKER
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun stopSco() {
        if (!scoOn) return
        scoOn = false
        runCatching {
            am.isBluetoothScoOn = false
            am.stopBluetoothSco()
        }
    }

    private fun requestFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setOnAudioFocusChangeListener(focusListener, main)
                    .build()
                focusRequest = request
                am.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusListener, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN)
            }
        }
    }

    private fun abandonFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusListener)
            }
        }
    }
}
