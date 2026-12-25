package dev.autobridge.projection.cluster

import android.media.MediaCodecList
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Looks at the device, not at the app: when these fail, [ClusterOnDeviceTest] cannot pass on it. */
@RunWith(AndroidJUnit4::class)
class DecoderCheckTest {
    @Test fun a_decoded_frame_reaches_gl() {
        Log.i("DecoderCheckTest", "through GL: ${ReferencePicture.cells}")
        assertTrue("a picture with light and dark parts", ReferencePicture.cells.run { max() - min() } > 80)
    }

    @Test fun a_decoder_returns_the_card() {
        val units = ReferencePicture.units()
        val results = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && "video/avc" in it.supportedTypes }
            .associate { it.name to runCatching { corner(it.name, units) }.getOrNull() }
        Log.i("DecoderCheckTest", "preferred ${ReferencePicture.preferredDecoder()}; top left Y,U,V: $results")
        assertTrue("$results", results.values.any { yuv -> yuv != null && yuv.zip(listOf(50, 128, 128)).all { (a, b) -> abs(a - b) < 8 } })
    }

    /** Y, U and V of a pixel in the card's first quarter. */
    private fun corner(name: String, units: List<ByteArray>): List<Int>? = ReferencePicture.firstFrame(name, units, null) { codec, out ->
        codec.getOutputImage(out)!!.planes.mapIndexed { index, plane ->
            val at = if (index == 0) 40 else 20
            plane.buffer.get(at * plane.rowStride + at * plane.pixelStride).toInt() and 0xFF
        }
    }
}
