package dev.autobridge.projection.cluster

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.view.Surface
import dev.autobridge.aareceiver.testpeer.TestPhone
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * What this device makes of the test card with none of the app's code involved: decoder, surface, GL.
 *
 * The app's screens are compared with this and not with the card itself, because an emulator without
 * hardware help distorts decoded frames on that way (blank, wrong colours, repeated columns). Such a
 * picture still shows whether the app crops, squeezes, turns or swaps it.
 */
object ReferencePicture {
    const val WIDTH = 800
    const val HEIGHT = 480
    private const val COLUMNS = 8
    private const val ROWS = 6

    val cells: List<Int> by lazy { cells(render(), 0, 0, WIDTH, HEIGHT) }

    /** The first units of a run of the cluster card: parameter sets, then frames. */
    fun units(): List<ByteArray> = ArrayList<ByteArray>().also { units ->
        TestVideo().stream(true, WIDTH, HEIGHT, object : TestPhone.Sink {
            override fun config(parameterSets: ByteArray) { units += parameterSets }
            override fun send(unit: ByteArray): Boolean { units += unit; return units.size < 5 }
        })
    }

    /** Average brightness of each cell of a grid laid over part of a picture. */
    fun cells(picture: Bitmap, left: Int, top: Int, width: Int, height: Int): List<Int> {
        val pixels = IntArray(width * height)
        picture.getPixels(pixels, 0, width, left, top, width, height)
        return (0 until ROWS * COLUMNS).map { cell ->
            val across = cell % COLUMNS * width / COLUMNS until (cell % COLUMNS + 1) * width / COLUMNS
            val down = cell / COLUMNS * height / ROWS until (cell / COLUMNS + 1) * height / ROWS
            down.sumOf { y -> across.sumOf { x -> Color.green(pixels[y * width + x]) } } / (across.count() * down.count())
        }
    }

    fun matches(seen: List<Int>): Boolean = seen.zip(cells).all { (a, b) -> abs(a - b) < 14 }

    /** Feeds [units] to a decoder and gives [onFrame] its first output buffer, to release. */
    fun <T> firstFrame(name: String, units: List<ByteArray>, surface: Surface?, onFrame: (MediaCodec, Int) -> T): T? {
        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.configure(MediaFormat.createVideoFormat("video/avc", WIDTH, HEIGHT), surface, null, 0)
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
                if (out >= 0) return onFrame(codec, out)
            }
            return null
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    fun preferredDecoder(): String = MediaCodec.createDecoderByType("video/avc").run { name.also { release() } }

    private fun render(): Bitmap {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY).also { EGL14.eglInitialize(it, IntArray(1), 0, IntArray(1), 0) }
        val configs = arrayOfNulls<EGLConfig>(1)
        val wanted = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE
        )
        EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, IntArray(1), 0)
        val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val target = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, WIDTH, EGL14.EGL_HEIGHT, HEIGHT, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, target, target, context)
        val texture = SurfaceTexture(IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0])
        val arrived = CountDownLatch(1)
        texture.setOnFrameAvailableListener({ arrived.countDown() }, Handler(Looper.getMainLooper()))
        val surface = Surface(texture)
        try {
            firstFrame(preferredDecoder(), units(), surface) { codec, out ->
                codec.releaseOutputBuffer(out, true)
                check(arrived.await(20, TimeUnit.SECONDS)) { "no frame reached the surface" }
                texture.updateTexImage()
            } ?: error("the decoder gave no frame")
            return draw(FloatArray(16).also(texture::getTransformMatrix))
        } finally {
            surface.release()
            texture.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, target)
            EGL14.eglDestroyContext(display, context)
        }
    }

    private fun draw(transform: FloatArray): Bitmap {
        fun shader(type: Int, source: String) = GLES20.glCreateShader(type).also { GLES20.glShaderSource(it, source); GLES20.glCompileShader(it) }
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, """
            attribute vec2 p; uniform mat4 m; varying vec2 v;
            void main() { gl_Position = vec4(p, 0.0, 1.0); v = (m * vec4(p * 0.5 + 0.5, 0.0, 1.0)).xy; }
        """.trimIndent()))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float; varying vec2 v; uniform samplerExternalOES t;
            void main() { gl_FragColor = texture2D(t, v); }
        """.trimIndent()))
        GLES20.glBindAttribLocation(program, 0, "p")
        GLES20.glLinkProgram(program)
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "m"), 1, false, transform, 0)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glViewport(0, 0, WIDTH, HEIGHT)
        val corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, corners.apply { rewind() })
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        val bytes = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4)
        GLES20.glReadPixels(0, 0, WIDTH, HEIGHT, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes)
        // GL reads from the bottom row up.
        val pixels = IntArray(WIDTH * HEIGHT) { at ->
            val from = ((HEIGHT - 1 - at / WIDTH) * WIDTH + at % WIDTH) * 4
            Color.rgb(bytes.get(from).toInt() and 0xFF, bytes.get(from + 1).toInt() and 0xFF, bytes.get(from + 2).toInt() and 0xFF)
        }
        return Bitmap.createBitmap(pixels, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    }
}
