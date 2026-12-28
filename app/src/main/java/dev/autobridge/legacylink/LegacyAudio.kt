package dev.autobridge.legacylink

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.autobridge.audio.AudioRoute
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Follows which output AutoBridge's own player should use while LegacyLink is on a screen.
 *
 * Android usually moves sound to an HDMI screen by itself, but Samsung DeX leaves it on the phone
 * unless its own setting says otherwise. A player may name its output; a web page may not, so sound
 * from the browser stays with the phone's choice. Main thread only.
 */
class LegacyAudio(context: Context, private val onOutput: (AudioDeviceInfo?) -> Unit) {
    private val manager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val scope = MainScope()
    private var current: Int? = null

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = apply()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = apply()
    }

    fun start() {
        manager?.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
        scope.launch { combine(LegacyLink.status, LegacyLink.configs) { _, _ -> }.collect { apply() } }
    }

    fun stop() {
        scope.cancel()
        manager?.unregisterAudioDeviceCallback(devices)
    }

    private fun apply() {
        val wanted = LegacyLink.config.soundOnDisplay && LegacyLink.status.value is LinkStatus.Connected
        val output = if (wanted) screenOutput(manager) else null
        if (output?.id == current) return
        current = output?.id
        onOutput(output)
    }

    companion object {
        /** The connected screen's sound output, or null when there is none or something better is connected. */
        fun screenOutput(manager: AudioManager?): AudioDeviceInfo? {
            val outputs = outputs(manager)
            val type = AudioRoute.screenOutput(outputs.map { it.type }) ?: return null
            return outputs.firstOrNull { it.type == type }
        }

        fun outputs(manager: AudioManager?): List<AudioDeviceInfo> =
            runCatching { manager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull().orEmpty().toList()

        /** Where the phone sends media that names no output, or null when this Android does not say. */
        fun systemOutput(manager: AudioManager?): AudioDeviceInfo? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
            val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            return runCatching { manager?.getAudioDevicesForAttributes(media)?.firstOrNull() }.getOrNull()
        }
    }
}
