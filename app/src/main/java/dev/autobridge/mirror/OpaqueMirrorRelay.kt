package dev.autobridge.mirror

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Passes the system-drawn mirror on to the car with its empty sides painted black.
 *
 * Android leaves the area beside the phone picture transparent, not black, so the car host's own
 * background shows through it: glaring white in the host's day theme. The app cannot colour that
 * background, and the display writes straight into the host's Surface, so nothing can be drawn
 * under it either. The display therefore renders into a texture here, and each frame is copied
 * unchanged, on the GPU, with every pixel opaque. Size and position stay the same, so
 * [dev.autobridge.input.DisplayTransform] needs to know nothing about it.
 *
 * Every entry point is called under the [MirrorCoordinator] lock and waits for the GL thread, which
 * never takes that lock.
 */
internal class OpaqueMirrorRelay {
    private companion object {
        const val TAG = "AutoBridgeRelay"
        const val GL_TIMEOUT_MS = 2_000L

        /** The first frame can reach the host before its Surface is on screen; see DuoScreenCompositor. */
        val REDRAW_AFTER_ATTACH_MS = longArrayOf(100L, 300L, 700L, 1_500L)

        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aPosition.xy * 0.5 + 0.5, 0.0, 1.0)).xy;
            }
        """

        /** Transparent pixels are black already (premultiplied), so only the alpha changes. */
        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = vec4(texture2D(uTexture, vTexCoord).rgb, 1.0);
            }
        """
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    // Everything below is touched on the GL thread only, except [input], read after a hand-off.
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var config: EGLConfig? = null
    private var program = 0
    private var texture: SurfaceTexture? = null
    private var hasFrame = false
    private var width = 0
    private var height = 0
    private val texMatrix = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

    @Volatile
    private var input: Surface? = null

    /**
     * Sends frames to [output] from now on and returns the Surface the display must draw into, the
     * same one each time. Null when this phone's GPU cannot do it; everything is released then, so
     * the caller can hand [output] to the display directly.
     */
    fun attach(output: Surface, outputWidth: Int, outputHeight: Int): Surface? {
        val gl = handler ?: HandlerThread("AutoBridgeRelay").let {
            it.start()
            thread = it
            Handler(it.looper).also { created -> handler = created }
        }
        gl.removeCallbacksAndMessages(this)
        val ready = runOnGl(gl) {
            width = outputWidth
            height = outputHeight
            bindWindow(output)
            if (program == 0) createProgram()
            val source = texture ?: createTexture(gl)
            source.setDefaultBufferSize(outputWidth, outputHeight)
            draw()
        }
        if (!ready) {
            release()
            return null
        }
        REDRAW_AFTER_ATTACH_MS.forEach { delay -> gl.postDelayed({ drawSafely() }, this, delay) }
        return input
    }

    /** Lets go of the car's Surface; the texture stays, ready for the next [attach]. */
    fun detach() {
        val gl = handler ?: return
        gl.removeCallbacksAndMessages(this)
        runOnGl(gl) { releaseWindow() }
    }

    fun release() {
        val gl = handler ?: return
        gl.removeCallbacksAndMessages(this)
        runOnGl(gl) { releaseAll() }
        thread?.quitSafely()
        thread = null
        handler = null
    }

    private fun runOnGl(gl: Handler, work: () -> Unit): Boolean {
        val done = CountDownLatch(1)
        var failure: Throwable? = null
        gl.post {
            failure = runCatching(work).exceptionOrNull()
            done.countDown()
        }
        if (!done.await(GL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "GL thread did not answer in ${GL_TIMEOUT_MS}ms")
            return false
        }
        failure?.let { Log.w(TAG, "GL work failed", it) }
        return failure == null
    }

    private fun bindWindow(output: Surface) {
        if (context == EGL14.EGL_NO_CONTEXT) createContext()
        releaseWindow()
        window = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        check(window != EGL14.EGL_NO_SURFACE) { "No window surface: ${EGL14.eglGetError()}" }
        check(EGL14.eglMakeCurrent(display, window, window, context)) { "Not current: ${EGL14.eglGetError()}" }
        // The display already paces the frames; waiting for the car's vsync would only add delay.
        EGL14.eglSwapInterval(display, 0)
    }

    private fun createContext() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)) { "No EGL display" }
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0)
        config = checkNotNull(configs[0].takeIf { count[0] > 0 }) { "No EGL config" }
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "No EGL context: ${EGL14.eglGetError()}" }
    }

    private fun createProgram() {
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source.trimIndent())
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "Shader: ${GLES20.glGetShaderInfoLog(shader)}" }
            return shader
        }
        val created = GLES20.glCreateProgram()
        GLES20.glAttachShader(created, compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER))
        GLES20.glAttachShader(created, compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER))
        GLES20.glLinkProgram(created)
        val status = IntArray(1)
        GLES20.glGetProgramiv(created, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { "Program: ${GLES20.glGetProgramInfoLog(created)}" }
        program = created
    }

    private fun createTexture(gl: Handler): SurfaceTexture {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES20.glBindTexture(target, ids[0])
        // Same size in and out, so nearest keeps the picture exactly as the system drew it.
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val created = SurfaceTexture(ids[0])
        created.setOnFrameAvailableListener({
            hasFrame = true
            drawSafely()
        }, gl)
        texture = created
        input = Surface(created)
        return created
    }

    private fun drawSafely() {
        runCatching { draw() }.onFailure { Log.w(TAG, "Frame not drawn", it) }
    }

    private fun draw() {
        if (window == EGL14.EGL_NO_SURFACE) return
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val source = texture
        if (source != null && hasFrame) {
            source.updateTexImage()
            source.getTransformMatrix(texMatrix)
            GLES20.glUseProgram(program)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexMatrix"), 1, false, texMatrix, 0)
            val position = GLES20.glGetAttribLocation(program, "aPosition")
            GLES20.glEnableVertexAttribArray(position)
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, quad)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        if (!EGL14.eglSwapBuffers(display, window)) {
            Log.w(TAG, "Car surface refused a frame: ${EGL14.eglGetError()}")
        }
    }

    private fun releaseWindow() {
        if (window == EGL14.EGL_NO_SURFACE) return
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, window)
        window = EGL14.EGL_NO_SURFACE
    }

    private fun releaseAll() {
        input?.release()
        input = null
        texture?.release()
        texture = null
        hasFrame = false
        releaseWindow()
        // The program and the texture name go with the context.
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        context = EGL14.EGL_NO_CONTEXT
        program = 0
        EGL14.eglReleaseThread()
    }
}
