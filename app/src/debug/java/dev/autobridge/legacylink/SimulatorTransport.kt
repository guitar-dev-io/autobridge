package dev.autobridge.legacylink

import android.content.Context
import android.graphics.Bitmap
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import android.view.PixelCopy
import dev.autobridge.design.ThemeMode
import dev.autobridge.design.ThemePreset
import dev.autobridge.logging.StructuredLog
import dev.autobridge.settings.AppearanceStore
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/**
 * The LegacyLink Simulator's way in, **debug builds only** (release has an empty stub).
 *
 * A Unix socket in the abstract namespace, reached from the computer with
 * `adb forward tcp:<port> localabstract:<applicationId>.legacylink`. Nothing listens on the
 * network, and a connection is served only when the peer is the adb shell or root, so another app
 * on the phone gets nothing. One JSON object per line, each answered with one line.
 */
internal object SimulatorTransport {
    const val AVAILABLE = true
    private const val TAG = "LEGACYLINK_SIM"
    private const val ROOT_UID = 0
    private const val SHELL_UID = 2000
    private const val MAX_LINE = 8 * 1024

    @Volatile
    var isClientConnected = false
        private set

    private var server: LocalServerSocket? = null
    private val main = Handler(Looper.getMainLooper())
    private val copier by lazy { Handler(HandlerThread("legacylink-copy").apply { start() }.looper) }

    fun start(context: Context) {
        if (server != null) return
        val app = context.applicationContext
        val socket = runCatching { LocalServerSocket("${app.packageName}.legacylink") }
            .onFailure { StructuredLog.w(TAG, "no socket: $it") }.getOrNull() ?: return
        server = socket
        thread(name = "legacylink-sim", isDaemon = true) {
            while (server === socket) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                serve(app, client)
            }
        }
    }

    private fun serve(context: Context, client: LocalSocket) {
        try {
            client.use { talk(context, it) }
        } catch (e: java.io.IOException) {
            StructuredLog.d(TAG, "simulator gone: $e")
        }
    }

    private fun talk(context: Context, client: LocalSocket) {
        val uid = runCatching { client.peerCredentials.uid }.getOrDefault(-1)
        if (uid != SHELL_UID && uid != ROOT_UID) {
            StructuredLog.w(TAG, "refused a connection from uid $uid")
            return
        }
        isClientConnected = true
        try {
            val input = client.inputStream.bufferedReader()
            val output = client.outputStream.bufferedWriter()
            while (true) {
                val line = input.readLine() ?: break
                if (line.length > MAX_LINE) break
                val reply = runCatching { handle(context, JSONObject(line)) }
                    .getOrElse { JSONObject().put("error", it.toString()) }
                output.write(reply.toString())
                output.newLine()
                output.flush()
            }
        } finally {
            isClientConnected = false
            main.post { LegacyInput.cancel() }
        }
    }

    private fun handle(context: Context, request: JSONObject): JSONObject {
        val type = request.getString("t")
        if (type == "frame") return frame(request.optBoolean("png"))
        return onMain {
            when (type) {
                "state" -> state(context)
                "set" -> {
                    LegacyLink.update(context, apply(LegacyLink.config, request))
                    state(context)
                }
                "connect" -> JSONObject().put("ok", LegacyLink.reconnect(context))
                "disconnect" -> {
                    LegacyLink.disconnect()
                    JSONObject().put("ok", true)
                }
                "hid" -> {
                    val contacts = HidDigitizerReport.decodeHex(request.getString("report"))
                    if (contacts == null) JSONObject().put("error", "not a digitizer report")
                    else {
                        val started = SystemClock.elapsedRealtimeNanos()
                        LegacyInput.frame(contacts)
                        JSONObject().put("contacts", contacts.size)
                            .put("dispatchMs", (SystemClock.elapsedRealtimeNanos() - started) / 1e6)
                    }
                }
                "key" -> {
                    val code = if (request.optString("code") == "back") KeyEvent.KEYCODE_BACK else request.getInt("code")
                    LegacyInput.key(code, true)
                    JSONObject().put("ok", LegacyInput.key(code, false))
                }
                "theme" -> {
                    AppearanceStore.update(context) { spec ->
                        spec.copy(
                            preset = ThemePreset.entries.firstOrNull { it.name == request.optString("preset") } ?: spec.preset,
                            mode = ThemeMode.entries.firstOrNull { it.name == request.optString("mode") } ?: spec.mode,
                        )
                    }
                    JSONObject().put("ok", true)
                }
                else -> JSONObject().put("error", "unknown request")
            }
        }
    }

    private fun apply(c: LegacyLinkConfig, r: JSONObject): LegacyLinkConfig {
        fun <T : Enum<T>> pick(key: String, all: List<T>, current: T) =
            all.firstOrNull { it.name == r.optString(key) } ?: current
        return c.copy(
            enabled = r.optBoolean("enabled", c.enabled),
            mode = pick("mode", ConnectionMode.entries, c.mode),
            profile = pick("profile", LegacyDisplayProfile.entries, c.profile),
            resolution = if (r.has("resolution")) LegacySize.parse(r.optString("resolution")) else c.resolution,
            densityDpi = r.optInt("densityDpi", c.densityDpi),
            scaling = pick("scaling", LegacyScaling.entries, c.scaling),
            overscanPercent = r.optInt("overscan", c.overscanPercent).coerceIn(0, LegacyViewport.MAX_OVERSCAN_PERCENT),
            calibration = if (r.has("calibration")) TouchCalibration.decode(r.optString("calibration")) else c.calibration,
            panes = pick("panes", LegacyPaneLayout.entries, c.panes),
            panel = pick("panel", LegacyPanel.entries, c.panel),
        )
    }

    private fun state(context: Context): JSONObject {
        val config = LegacyLink.config
        val stats = LegacyStats.snapshot()
        val spec = AppearanceStore.current()
        return JSONObject()
            .put("status", LegacyLink.status.value.toString())
            .put("enabled", config.enabled)
            .put("mode", config.mode.name)
            .put("profile", config.profile.name)
            .put("window", LegacyLink.topWindow?.javaClass?.simpleName ?: "")
            .put("displays", JSONArray(LegacyLink.displays(context).map { "#${it.id} ${it.name}" }))
            .put("events", JSONArray(LegacyInput.recentEvents()))
            .put("delivered", LegacyInput.delivered)
            .put("frames", stats.frames)
            .put("fps", stats.framesPerSecond.toDouble())
            .put("drawMs", stats.lastDrawMs.toDouble())
            .put("maxDrawMs", stats.maxDrawMs.toDouble())
            .put("cpu", stats.cpuPercent.toDouble())
            .put("memoryMb", stats.memoryMb)
            .put("presets", JSONArray(ThemePreset.entries.map { it.name }))
            .put("preset", spec.preset.name)
            .put("themeMode", spec.mode.name)
    }

    /** What is on the legacy display, copied from its window. */
    private fun frame(png: Boolean): JSONObject {
        val done = CountDownLatch(1)
        var bitmap: Bitmap? = null
        main.post {
            val window = LegacyLink.topWindow?.window
            val view = window?.decorView
            if (window == null || view == null || view.width <= 0 || view.height <= 0) {
                done.countDown()
                return@post
            }
            val target = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            runCatching {
                PixelCopy.request(window, target, { result ->
                    if (result == PixelCopy.SUCCESS) bitmap = target
                    done.countDown()
                }, copier)
            }.onFailure { done.countDown() }
        }
        done.await(2, TimeUnit.SECONDS)
        val shot = bitmap ?: return JSONObject().put("error", "nothing on the legacy display")
        val bytes = ByteArrayOutputStream()
        shot.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 80, bytes)
        return JSONObject()
            .put("width", shot.width)
            .put("height", shot.height)
            .put("type", if (png) "image/png" else "image/jpeg")
            .put("image", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
            .also { shot.recycle() }
    }

    private fun onMain(block: () -> JSONObject): JSONObject {
        val done = CountDownLatch(1)
        var reply = JSONObject().put("error", "the app's main thread did not answer")
        main.post {
            reply = runCatching(block).getOrElse { JSONObject().put("error", it.toString()) }
            done.countDown()
        }
        done.await(3, TimeUnit.SECONDS)
        return reply
    }
}
