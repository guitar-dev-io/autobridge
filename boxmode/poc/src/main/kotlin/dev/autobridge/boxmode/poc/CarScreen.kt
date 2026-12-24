package dev.autobridge.boxmode.poc

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.FrameLayout
import dev.autobridge.boxmode.input.CarTouch
import dev.autobridge.boxmode.session.VideoMode

/**
 * The car's screen while the car lets us use it: Box Mode's own view tree, in a window on a
 * private virtual display, drawn by the GPU straight into an H.264 encoder.
 *
 * The display shows only what this app puts there, so it needs no screen capture consent, no
 * special permission and no other app's cooperation. Created and [close]d on the main thread.
 */
class CarScreen(
    context: Context,
    mode: VideoMode,
    private val onConfig: (ByteArray) -> Unit,
    private val onFrame: (data: ByteArray, timestampUs: Long, key: Boolean) -> Unit,
    private val onFailed: () -> Unit
) {
    private val thread = HandlerThread("box-encoder").apply { start() }
    private val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val display: android.hardware.display.VirtualDisplay
    private val presentation: Presentation
    private val root: BoxRootView
    @Volatile private var closed = false

    init {
        val surface = try {
            encoder.setCallback(Output(), Handler(thread.looper))
            encoder.configure(format(mode), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.createInputSurface().also { encoder.start() }
        } catch (error: Exception) {
            encoder.release()
            thread.quitSafely()
            throw error
        }
        display = context.getSystemService(DisplayManager::class.java).createVirtualDisplay(
            "AutoBridgeBox", mode.width, mode.height, mode.densityDpi, surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        )
        surface.release() // the display and the encoder hold their own references
        presentation = Presentation(context, display.display)
        root = BoxRootView(presentation.context, mode.densityDpi)
        // The stream is always a standard size; the car's panel shows the middle of it.
        val visible = FrameLayout.LayoutParams(mode.visible.width, mode.visible.height, android.view.Gravity.CENTER)
        presentation.window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        presentation.setContentView(FrameLayout(presentation.context).apply { addView(root, visible) })
        presentation.setOnDismissListener { if (!closed) onFailed() }
        presentation.show()
        Log.i(TAG, "screen ${mode.width}x${mode.height}@${mode.fps} visible ${mode.visible} encoder ${encoder.name}")
    }

    fun touch(touch: CarTouch) = root.onCarTouch(touch)

    fun requestKeyFrame() {
        if (!closed) runCatching { encoder.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    fun close() {
        if (closed) return
        closed = true
        // Window, then display, then encoder: nothing may draw into a surface that is gone.
        runCatching { presentation.dismiss() }
        display.release()
        runCatching { encoder.stop() }
        encoder.release()
        thread.quitSafely()
    }

    private fun format(mode: VideoMode) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, mode.width, mode.height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, (mode.width * mode.height * 4).coerceIn(2_000_000, 12_000_000))
        setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        // Baseline has no reordering, and is the profile head units decode without delay.
        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        setInteger(
            MediaFormat.KEY_LEVEL,
            if (mode.width * mode.height > 1280 * 720) MediaCodecInfo.CodecProfileLevel.AVCLevel42 else MediaCodecInfo.CodecProfileLevel.AVCLevel32
        )
        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, mode.fps.toFloat())
        // A still screen produces no frames of its own; some head units take that for a dead link.
        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
    }

    /** Runs on the encoder thread. */
    private inner class Output : MediaCodec.Callback() {
        private var frames = 0
        private var bytes = 0L
        private var since = SystemClock.elapsedRealtime()

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (closed) return
            try {
                val data = ByteArray(info.size)
                codec.getOutputBuffer(index)?.run { position(info.offset); get(data) }
                codec.releaseOutputBuffer(index, false)
                if (data.isEmpty()) return
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return onConfig(data)
                onFrame(data, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                count(data.size)
            } catch (error: IllegalStateException) {
                if (!closed) onError(codec, error)
            }
        }

        private fun count(size: Int) {
            frames++
            bytes += size
            val elapsed = SystemClock.elapsedRealtime() - since
            if (elapsed < 5_000) return
            Log.i(TAG, "video ${"%.1f".format(frames * 1000f / elapsed)} fps, ${bytes * 8 / elapsed} kbit/s")
            frames = 0
            bytes = 0
            since += elapsed
        }

        override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) = onError(codec, error as Exception)
        private fun onError(codec: MediaCodec, error: Exception) {
            Log.w(TAG, "encoder ${codec.runCatching { name }.getOrNull()} failed", error)
            onFailed()
        }

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
    }
}

internal const val TAG = "AutoBridgeBox"
