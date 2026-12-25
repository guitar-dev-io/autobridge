package dev.autobridge.projection.cluster

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import dev.autobridge.aareceiver.testpeer.TestPhone

/**
 * A real H.264 stream of a test card, so the receiver's decoder has real work. NOT a map: four
 * coloured quarters, which show at a glance whether all of the frame is visible and the right way
 * up. Only the first frame of a run is a key frame, as with a real projection.
 */
class TestVideo : TestPhone.VideoSource {
    /** Quarter colours, clockwise from the top left, as Y, U, V. */
    private val cluster = listOf(intArrayOf(81, 90, 240), intArrayOf(145, 54, 34), intArrayOf(210, 16, 146), intArrayOf(41, 240, 110))
    private val main = listOf(intArrayOf(170, 166, 16), intArrayOf(106, 202, 222), intArrayOf(180, 128, 128), intArrayOf(60, 128, 128))

    override fun stream(cluster: Boolean, width: Int, height: Int, sink: TestPhone.Sink) {
        val codec = MediaCodec.createEncoderByType("video/avc")
        try {
            codec.configure(MediaFormat.createVideoFormat("video/avc", width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 10)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3_600)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val card = card(if (cluster) this.cluster else main, width, height)
            val info = MediaCodec.BufferInfo()
            var frame = 0L
            while (true) {
                val slot = codec.dequeueInputBuffer(20_000)
                if (slot >= 0) {
                    val image = codec.getInputImage(slot)!!
                    image.planes.forEachIndexed { index, plane ->
                        val source = card[index]
                        val across = if (index == 0) width else width / 2
                        val row = ByteArray(across)
                        for (y in 0 until if (index == 0) height else height / 2) {
                            source.copyInto(row, 0, y * across, (y + 1) * across)
                            if (plane.pixelStride == 1) { plane.buffer.position(y * plane.rowStride); plane.buffer.put(row) }
                            else for (x in 0 until across) plane.buffer.put(y * plane.rowStride + x * plane.pixelStride, row[x])
                        }
                    }
                    codec.queueInputBuffer(slot, 0, width * height * 3 / 2, frame++ * 100_000, 0)
                }
                var out = codec.dequeueOutputBuffer(info, 20_000)
                while (out >= 0) {
                    val unit = ByteArray(info.size).also { codec.getOutputBuffer(out)!!.apply { position(info.offset) }.get(it) }
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    codec.releaseOutputBuffer(out, false)
                    if (config) sink.config(unit) else if (!sink.send(unit)) return
                    out = codec.dequeueOutputBuffer(info, 0)
                }
                Thread.sleep(250)
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    private fun card(colors: List<IntArray>, width: Int, height: Int): List<ByteArray> = (0..2).map { plane ->
        val w = if (plane == 0) width else width / 2
        val h = if (plane == 0) height else height / 2
        ByteArray(w * h) { at ->
            val right = at % w >= w / 2
            val lower = at / w >= h / 2
            colors[if (!lower) (if (right) 1 else 0) else if (right) 2 else 3][plane].toByte()
        }
    }

    companion object {
        /** What the cluster card's quarters look like on screen, clockwise from the top left. */
        val CLUSTER_RGB = listOf(0xFF0000, 0x00FF00, 0xFFFF00, 0x0000FF)
    }
}
