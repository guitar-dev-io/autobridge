package dev.autobridge.virtualruntime.poc

import android.app.Activity
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.autobridge.virtualruntime.GuestApk
import dev.autobridge.virtualruntime.VirtualSlot

/** Two panes, two instances of the bundled sample, and a log that can be read without a computer. */
class PocActivity : Activity() {
    private class Pane(val view: TextureView, val slot: VirtualSlot) {
        var surface: Surface? = null
        var attached = true
        var frames = 0
    }

    private val panes = mutableListOf<Pane>()
    private lateinit var log: TextView
    private lateinit var stats: TextView
    private val lines = ArrayDeque<String>()
    private val handler = Handler(Looper.getMainLooper())
    private var small = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 90, 0, 60) }
        stats = TextView(this).apply { textSize = 12f }
        root.addView(stats)
        val row = LinearLayout(this)
        repeat(2) { row.addView(pane(it), LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(4, 4, 4, 4) }) }
        root.addView(row, LinearLayout.LayoutParams(-1, 0, 2f))
        val buttons = LinearLayout(this)
        button(buttons, "Start") { start() }
        button(buttons, "In 8 s") { handler.postDelayed(::start, 8000) }
        button(buttons, "Surface") { toggleSurface() }
        button(buttons, "Resize") { resize() }
        button(buttons, "Stop") { panes.forEach { it.slot.stop() } }
        root.addView(buttons)
        log = TextView(this).apply { textSize = 10f }
        root.addView(log, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        tick()
    }

    private fun button(row: LinearLayout, label: String, action: () -> Unit) {
        row.addView(
            Button(this).apply { text = label; textSize = 11f; setOnClickListener { action() } },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
    }

    private fun pane(index: Int): TextureView {
        val view = TextureView(this)
        val pane = Pane(view, VirtualSlot(this, index) { note("${"AB"[index]}: $it") })
        panes += pane
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                pane.surface = Surface(texture)
                if (pane.attached) pane.slot.setSurface(pane.surface)
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                texture.setDefaultBufferSize(width, height)
                pane.slot.resize(width, height, dpi())
            }

            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                pane.slot.setSurface(null)
                pane.surface?.release()
                pane.surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
                pane.frames++
            }
        }
        view.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) v.parent.requestDisallowInterceptTouchEvent(true)
            pane.slot.touch(event)
            true
        }
        return view
    }

    private fun dpi() = resources.displayMetrics.densityDpi

    private fun start() {
        val apk = try {
            GuestApk.import(this, "sample", assets.open("sample.apk"))
        } catch (e: Exception) {
            note("refused: $e")
            return
        }
        note("start, host window focus=${hasWindowFocus()}")
        panes.forEach {
            it.attached = true
            it.slot.start(apk, it.surface, it.view.width, it.view.height, dpi())
        }
    }

    private fun toggleSurface() = panes.forEach {
        it.attached = !it.attached
        it.slot.setSurface(it.surface.takeIf { _ -> it.attached })
    }

    private fun resize() {
        small = !small
        panes[0].view.layoutParams = LinearLayout.LayoutParams(0, -1, if (small) 0.5f else 1f)
        panes[0].view.requestLayout()
    }

    private fun tick() {
        val rates = panes.joinToString("  ") { pane -> "${"AB"[panes.indexOf(pane)]} ${pane.frames} fps".also { pane.frames = 0 } }
        stats.text = "Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT})  " +
            "dev options ${global("development_settings_enabled")}  USB debugging ${global("adb_enabled")}  " +
            "wireless ${global("adb_wifi_enabled")}\n$rates"
        Log.i(TAG, rates)
        handler.postDelayed(::tick, 1000)
    }

    private fun global(name: String): String =
        runCatching { if (Settings.Global.getInt(contentResolver, name, 0) == 1) "ON" else "off" }.getOrDefault("?")

    private fun note(text: String) {
        Log.i(TAG, text)
        lines.addFirst(text)
        while (lines.size > 14) lines.removeLast()
        log.text = lines.joinToString("\n")
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        panes.forEach { it.slot.stop() }
        super.onDestroy()
    }

    private companion object {
        const val TAG = "VrPoc"
    }
}
