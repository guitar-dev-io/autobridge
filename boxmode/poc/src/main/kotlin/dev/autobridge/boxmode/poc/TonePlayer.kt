package dev.autobridge.boxmode.poc

import dev.autobridge.boxmode.session.AudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** A quiet 440 Hz tone in the car's PCM format, sent at the speed it plays. */
class TonePlayer(private val sink: AudioSink, private val send: (pcm: ByteArray, timestampUs: Long) -> Boolean) {
    @Volatile private var playing = true
    private val thread = Thread(::run, "box-tone").apply { isDaemon = true; start() }

    fun stop() {
        playing = false
        thread.interrupt()
    }

    private fun run() {
        if (sink.bits != 16) return
        val start = System.nanoTime()
        var sample = 0L
        try {
            while (playing) {
                val chunk = ByteBuffer.allocate(CHUNK * sink.channels * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until CHUNK) {
                    val value = (sin(2 * PI * 440 * (sample + i) / sink.sampleRate) * 6_000).toInt().toShort()
                    repeat(sink.channels) { chunk.putShort(value) }
                }
                val at = start + sample * 1_000_000_000L / sink.sampleRate
                // A chunk the car has no room for is skipped, not saved: late sound is worse than a gap.
                send(chunk.array(), at / 1000)
                sample += CHUNK
                val ahead = at - LEAD_NS - System.nanoTime()
                if (ahead > 0) Thread.sleep(ahead / 1_000_000, (ahead % 1_000_000).toInt())
            }
        } catch (_: InterruptedException) {
            // stop()
        }
    }

    private companion object {
        const val CHUNK = 1024
        const val LEAD_NS = 60_000_000L
    }
}
