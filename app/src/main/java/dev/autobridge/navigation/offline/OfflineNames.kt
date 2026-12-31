package dev.autobridge.navigation.offline

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.autobridge.i18n.AppLocale
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.Suggestion
import dev.autobridge.navigation.search.OfflinePlaces
import dev.autobridge.navigation.search.PlaceIndex
import dev.autobridge.navigation.search.PlaceRank
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The place names of the downloaded maps. Each map gets its index once, in the background, kept
 * beside the map so that it goes when the map does.
 */
object OfflineNames : OfflinePlaces {
    private lateinit var app: Context

    /** One thread below everything else: a country takes a while and nobody waits for it. */
    private val builder = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor { work ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            work.run()
        }, "place-names")
    }.asCoroutineDispatcher())

    @Volatile private var indexes: Map<File, PlaceIndex> = emptyMap()

    private val _preparing = MutableStateFlow(false)
    val preparing: StateFlow<Boolean> = _preparing.asStateFlow()

    override val ready: Boolean get() = indexes.isNotEmpty()

    /** Called whenever the maps on the phone may have changed. */
    fun refresh(context: Context, maps: () -> List<InstalledMap>) {
        app = context.applicationContext
        builder.launch {
            try {
                val files = maps().associateWith { File(it.tiles.parentFile, PlaceIndex.FILE) }
                use(files.values)
                files.filterValues { !it.isFile }.forEach { (map, file) ->
                    _preparing.value = true
                    val began = SystemClock.elapsedRealtime()
                    try {
                        PlaceIndex.build(map.tiles, file)
                        Log.i(TAG, "names of ${map.regionId}: ${file.length() / 1024} KB in ${SystemClock.elapsedRealtime() - began} ms")
                    } catch (error: IOException) {
                        // Deleted meanwhile, no room, or a map that cannot be read: searching goes on without it.
                        Log.w(TAG, "no names from ${map.regionId}", error)
                    }
                    use(files.values)
                }
            } finally {
                _preparing.value = false
            }
        }
    }

    private fun use(files: Collection<File>) {
        val now = indexes
        indexes = files.filter { it.isFile }.associateWith { now[it] ?: PlaceIndex(it) }
    }

    override suspend fun search(query: String, here: GeoPoint?, limit: Int): List<Suggestion> =
        ask { index, language, stop -> index.search(query, here, language, limit, stop) }
            .let { found -> if (found.size == 1) found[0] else PlaceRank.merge(query, here, found, limit) }

    override suspend fun nearby(kind: String, here: GeoPoint, limit: Int): List<Suggestion> =
        ask { index, language, stop -> index.nearby(kind, here, language, limit, cancelled = stop) }
            .let { found -> if (found.size == 1) found[0] else PlaceRank.nearest(here, found, limit) }

    private suspend fun ask(question: (PlaceIndex, String, () -> Boolean) -> List<Suggestion>): List<List<Suggestion>> {
        val all = indexes.values
        if (all.isEmpty()) return emptyList()
        return withContext(Dispatchers.IO) {
            val language = AppLocale.rebase(app).resources.configuration.locales[0].language
            all.map { index ->
                try {
                    question(index, language) { !isActive }
                } catch (error: IOException) {
                    Log.w(TAG, "names not readable", error)
                    emptyList()
                }
            }.also { ensureActive() }
        }
    }

    private const val TAG = "AutoBridgeOffline"
}
