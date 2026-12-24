package dev.autobridge.boxmode.session

import dev.autobridge.boxmode.input.TouchPoint
import dev.autobridge.boxmode.layout.BoxScreen
import dev.autobridge.boxmode.wire.Codecs
import dev.autobridge.boxmode.wire.ProtoMessage

/**
 * One video mode the head unit offers. The stream is always [width] x [height]; [marginX] and
 * [marginY] are how much of it, both sides together, the car's panel cuts off.
 */
data class VideoMode(
    val index: Int, val width: Int, val height: Int, val fps: Int,
    val densityDpi: Int, val marginX: Int, val marginY: Int, val codec: Int
) {
    /** The part of the stream the driver can see, which is what Box Mode lays out. */
    val visible: BoxScreen get() = BoxScreen(width - marginX, height - marginY, densityDpi)
}

data class AudioSink(val channel: Int, val sampleRate: Int, val bits: Int, val channels: Int)

/** What this head unit can do, read from its service discovery response. Nothing is guessed by model. */
data class HeadUnitCapabilities(
    val name: String,
    val videoChannel: Int?,
    val videoModes: List<VideoMode>,
    val mediaAudio: AudioSink?,
    val inputChannel: Int?,
    /** The touch panel's own coordinate space, or null for a unit without one. */
    val touchPanel: Pair<Int, Int>?,
    val keycodes: Set<Int>,
    val sensorChannel: Int?,
    val sensors: Set<Int>
) {
    /** H.264 is the one codec every phone can encode and every head unit must take. */
    fun chooseMode(offered: List<Int>): VideoMode? {
        val usable = videoModes.filter { it.codec == Codecs.H264 }
        return offered.firstNotNullOfOrNull { index -> usable.firstOrNull { it.index == index } } ?: usable.firstOrNull()
    }

    /** From the touch panel's coordinates to the visible part of [mode]. */
    fun toScreen(point: TouchPoint, mode: VideoMode): TouchPoint {
        val (panelWidth, panelHeight) = touchPanel ?: return point
        val screen = mode.visible
        // Some units report the panel as the whole stream, margins included; others as what is visible.
        if (panelWidth == mode.width && panelHeight == mode.height) {
            return point.copy(x = point.x - mode.marginX / 2, y = point.y - mode.marginY / 2)
        }
        return point.copy(
            x = (point.x.toLong() * screen.width / panelWidth).toInt(),
            y = (point.y.toLong() * screen.height / panelHeight).toInt()
        )
    }

    companion object {
        private val SIZES = mapOf(
            1 to (800 to 480), 2 to (1280 to 720), 3 to (1920 to 1080), 4 to (2560 to 1440), 5 to (3840 to 2160),
            6 to (720 to 1280), 7 to (1080 to 1920), 8 to (1440 to 2560), 9 to (2160 to 3840)
        )
        private const val FPS_60 = 1
        private const val MEDIA_STREAM = 3
        private const val DEFAULT_DENSITY = 160

        fun parse(response: ProtoMessage): HeadUnitCapabilities {
            var result = HeadUnitCapabilities(
                name = response.string(14) ?: response.message(17)?.string(1) ?: response.string(2) ?: "Head unit",
                videoChannel = null, videoModes = emptyList(), mediaAudio = null, inputChannel = null,
                touchPanel = null, keycodes = emptySet(), sensorChannel = null, sensors = emptySet()
            )
            for (service in response.messages(1)) {
                val id = service.int(1) ?: continue
                service.message(3)?.let { sink ->
                    // The main display only: an instrument cluster is a second sink with a display type.
                    if (sink.has(4) && (sink.int(7) ?: 0) == 0 && result.videoChannel == null) {
                        result = result.copy(videoChannel = id, videoModes = sink.messages(4).mapIndexedNotNull(::videoMode))
                    }
                    val audio = sink.message(3)
                    if (audio != null && sink.int(2) == MEDIA_STREAM && (sink.int(1) ?: Codecs.PCM) == Codecs.PCM && result.mediaAudio == null) {
                        result = result.copy(
                            mediaAudio = AudioSink(id, audio.int(1) ?: 48_000, audio.int(2) ?: 16, audio.int(3) ?: 2)
                        )
                    }
                }
                service.message(4)?.let { input ->
                    if ((input.int(5) ?: 0) == 0 && result.inputChannel == null) {
                        val panel = input.message(2)
                        result = result.copy(
                            inputChannel = id,
                            touchPanel = panel?.let { (it.int(1) ?: 0) to (it.int(2) ?: 0) }?.takeIf { it.first > 0 && it.second > 0 },
                            keycodes = input.ints(1).toSet()
                        )
                    }
                }
                service.message(2)?.let { source ->
                    result = result.copy(sensorChannel = id, sensors = source.messages(1).mapNotNull { it.int(1) }.toSet())
                }
            }
            return result
        }

        private fun videoMode(index: Int, config: ProtoMessage): VideoMode? {
            val (width, height) = SIZES[config.int(1)] ?: return null
            val marginX = config.int(3) ?: 0
            val marginY = config.int(4) ?: 0
            if (marginX !in 0 until width || marginY !in 0 until height) return null
            return VideoMode(
                index, width, height, if (config.int(2) == FPS_60) 60 else 30,
                config.int(5)?.takeIf { it > 0 } ?: DEFAULT_DENSITY, marginX, marginY, config.int(10) ?: Codecs.H264
            )
        }
    }
}
