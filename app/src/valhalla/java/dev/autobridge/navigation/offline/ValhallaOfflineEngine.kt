package dev.autobridge.navigation.offline

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.valhalla.valhalla.Valhalla
import com.valhalla.valhalla.ValhallaException
import dev.autobridge.navigation.route.Coverage
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.OfflineEngine
import dev.autobridge.navigation.route.RoutingError
import dev.autobridge.navigation.route.RoutingException
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Valhalla Mobile over the installed road tiles. One native engine at a time, on one background
 * thread that owns it: opened by the first request, closed again after a few idle minutes so its
 * memory is only held while somebody is navigating.
 *
 * A native fault cannot be caught here. Each call therefore leaves a marker file behind while it
 * runs; one found at the next start means the app died in the middle, and the tiles are read
 * through once before they are used again.
 */
internal class ValhallaOfflineEngine(
    context: Context,
    private val store: RegionStore,
    private val onDamaged: () -> Unit
) : OfflineEngine {
    private val dir = File(context.noBackupFilesDir, "valhalla").apply { mkdirs() }
    private val marker = File(dir, "running")
    private val thread = Executors.newSingleThreadExecutor { work ->
        Thread({
            android.os.Process.setThreadPriority(BELOW_THE_MAP)
            work.run()
        }, "offline-routing")
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)

    // Only touched on [thread].
    private var engine: Valhalla? = null
    private var openGraph: RegionStore.Graph? = null
    private var idle: Job? = null
    private var suspect = marker.exists()

    override suspend fun coverage(points: List<GeoPoint>): Coverage = withContext(Dispatchers.IO) {
        store.graphFor(points)?.coverage(points) ?: Coverage.NONE
    }

    override suspend fun route(points: List<GeoPoint>, request: String) = ask(points) { it.routeRaw(request) }

    override suspend fun trace(points: List<GeoPoint>, request: String) = ask(points) { it.traceAttributesRaw(request) }

    /** Cancelling stops the wait at once, and skips the call if it has not begun. */
    private suspend fun ask(points: List<GeoPoint>, call: (Valhalla) -> String): String = suspendCancellableCoroutine { waiting ->
        val job = scope.launch {
            val answer = runCatching {
                val graph = store.graphFor(points) ?: throw RoutingException(RoutingError.NO_OFFLINE_DATA)
                val started = SystemClock.elapsedRealtime()
                val text = guarded { call(open(graph)) }
                Log.i(TAG, "answered in ${SystemClock.elapsedRealtime() - started} ms, ${text.length} characters")
                text
            }
            closeWhenIdle()
            val failure = answer.exceptionOrNull()?.let(::typed)
            if (failure?.error == RoutingError.OFFLINE_DAMAGED) onDamaged()
            if (waiting.isActive) failure?.let(waiting::resumeWithException) ?: waiting.resume(answer.getOrThrow())
        }
        waiting.invokeOnCancellation { job.cancel() }
    }

    private fun open(graph: RegionStore.Graph): Valhalla {
        engine?.takeIf { openGraph === graph }?.let { return it }
        close()
        if (suspect) {
            Log.w(TAG, "the app ended during a calculation; checking the road tiles")
            if (store.damaged().isNotEmpty()) throw RoutingException(RoutingError.OFFLINE_DAMAGED)
            suspect = false
        }
        val config = File(dir, "valhalla.json")
        config.writeText(config(graph))
        return Valhalla(config.path).also {
            engine = it
            openGraph = graph
        }
    }

    /** Valhalla's own defaults, pointed at the tiles and held to a phone's memory. */
    private fun config(graph: RegionStore.Graph): String {
        val defaults = Valhalla::class.java.getResourceAsStream("/com/valhalla/valhalla/default.json")
            ?: throw RoutingException(RoutingError.OFFLINE_DAMAGED, "no default configuration")
        val json = JSONObject(defaults.use { it.readBytes().decodeToString() })
        json.getJSONObject("mjolnir").apply {
            listOf("tile_extract", "traffic_extract", "admin", "landmarks", "timezone", "transit_dir", "transit_feeds_dir").forEach(::remove)
            put("tile_dir", graph.tileDir.path)
            put("max_cache_size", CACHE_BYTES)
        }
        json.getJSONObject("additional_data").remove("elevation")
        json.getJSONObject("thor").put("clear_reserved_memory", true)
        return json.toString()
    }

    private fun <T> guarded(call: () -> T): T {
        runCatching { marker.createNewFile() }
        try {
            return call()
        } finally {
            marker.delete()
        }
    }

    private fun closeWhenIdle() {
        idle?.cancel()
        idle = scope.launch {
            delay(IDLE_MS)
            close()
        }
    }

    private fun close() {
        engine?.close()
        engine = null
        openGraph = null
    }

    private fun typed(error: Throwable): RoutingException = when (error) {
        is RoutingException -> error
        is ValhallaException -> {
            // The number is only in the text: ValhallaError(code=442, No path could be found for input).
            val code = CODE.find(error.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            Log.i(TAG, "no answer: ${error.message}")
            // 1xx: the request, as a point far from any road; 4xx: no path between the points.
            RoutingException(if (code in 100..499) RoutingError.NO_ROUTE else RoutingError.OFFLINE_DAMAGED, error.message)
        }
        else -> {
            Log.w(TAG, "the offline engine failed", error)
            RoutingException(RoutingError.OFFLINE_DAMAGED, error.message)
        }
    }

    private companion object {
        /** Gives way to drawing, without being moved to the slow cores as BACKGROUND would be. */
        const val BELOW_THE_MAP = 5
        const val TAG = "AutoBridgeOffline"
        const val CACHE_BYTES = 96L * 1024 * 1024
        const val IDLE_MS = 3 * 60_000L
        val CODE = Regex("code=(-?\\d+)")
    }
}
