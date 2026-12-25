package dev.autobridge.projection.cluster

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.autobridge.aareceiver.testpeer.TestPhone
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Looks at the device, not at the app: whether its H.264 decoders return the test card, and whether a
 * decoded frame survives the way through a surface into GL. An emulator without hardware help can
 * lose it there, and [ClusterOnDeviceTest] then sees blank pictures that are not the app's doing.
 */
@RunWith(AndroidJUnit4::class)
class DecoderCheckTest {
    private val units = ArrayList<ByteArray>().also { units ->
        TestVideo().stream(true, 800, 480, object : TestPhone.Sink {
            override fun config(parameterSets: ByteArray) { units += parameterSets }
            override fun send(unit: ByteArray): Boolean { units += unit; return units.size < 5 }
        })
    }

    @Test fun a_decoded_frame_reaches_gl() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY).also { EGL14.eglInitialize(it, IntArray(1), 0, IntArray(1), 0) }
        val configs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE), 0, configs, 0, 1, IntArray(1), 0)
        val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val target = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, target, target, context)
        val name = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        val texture = SurfaceTexture(name)
        val arrived = CountDownLatch(1)
        texture.setOnFrameAvailableListener({ arrived.countDown() }, Handler(Looper.getMainLooper()))
        val surface = Surface(texture)
        try {
            firstPixel(MediaCodec.createDecoderByType("video/avc").run { this.name.also { release() } }, surface)
            assertTrue("a frame", arrived.await(10, TimeUnit.SECONDS))
            texture.updateTexImage()
            fun shader(type: Int, source: String) = GLES20.glCreateShader(type).also { GLES20.glShaderSource(it, source); GLES20.glCompileShader(it) }
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 p; void main() { gl_Position = vec4(p, 0.0, 1.0); }"))
            // One point of the picture, a quarter in from the top left whichever way up it is stored.
            GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES t; void main() { gl_FragColor = texture2D(t, vec2(0.25, 0.25)); }"))
            GLES20.glLinkProgram(program)
            GLES20.glUseProgram(program)
            val corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).apply { rewind() }
            GLES20.glEnableVertexAttribArray(0)
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, corners)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            val pixel = ByteBuffer.allocateDirect(4).also { GLES20.glReadPixels(8, 8, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, it) }
            val rgb = (0..2).map { pixel.get(it).toInt() and 0xFF }
            Log.i("DecoderCheckTest", "through GL: $rgb")
            assertTrue("red expected, got $rgb", rgb[0] > 180 && rgb[1] < 70 && rgb[2] < 70)
        } finally {
            surface.release()
            texture.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, target)
            EGL14.eglDestroyContext(display, context)
        }
    }

    @Test fun some_decoder_returns_the_card() {
        val results = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && "video/avc" in it.supportedTypes }
            .associate { it.name to runCatching { firstPixel(it.name) }.getOrElse { e -> e.toString() } }
        val preferred = MediaCodec.createDecoderByType("video/avc").run { name.also { release() } }
        Log.i("DecoderCheckTest", "preferred $preferred; top left luma: $results")
        assertTrue("$results", results.values.any { it == "81" || it == "80" || it == "82" })
    }

    /** The luma of a pixel in the card's first quarter, which is 81; with a [surface], shows the frame there instead. */
    private fun firstPixel(name: String, surface: Surface? = null): String {
        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.configure(MediaFormat.createVideoFormat("video/avc", 800, 480), surface, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var next = 0
            repeat(400) {
                if (next < units.size) codec.dequeueInputBuffer(10_000).takeIf { it >= 0 }?.let { slot ->
                    codec.getInputBuffer(slot)!!.put(units[next])
                    codec.queueInputBuffer(slot, 0, units[next].size, next * 100_000L, if (next == 0) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
                    next++
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                if (out >= 0 && surface != null) return "shown".also { codec.releaseOutputBuffer(out, true); Thread.sleep(500) }
                if (out >= 0) return (codec.getOutputBuffer(out)!!.get(info.offset + 800 * 40 + 40).toInt() and 0xFF).toString()
            }
            return "no frame"
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }
}
