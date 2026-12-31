package dev.autobridge.navigation.offline

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import dev.autobridge.BuildConfig
import dev.autobridge.navigation.route.Coverage
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.HttpClient
import dev.autobridge.navigation.route.OfflineRoutingProvider
import dev.autobridge.navigation.route.RouteSettings
import dev.autobridge.navigation.route.ValhallaRoutingProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What is happening to one package that is not simply installed or absent. */
sealed interface PackageWork {
    data object Queued : PackageWork
    data class Running(val done: Long, val total: Long) : PackageWork {
        val percent get() = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
    }
    data object Installing : PackageWork
    /** Stopped by the user; what was fetched is kept. */
    data class Paused(val done: Long, val total: Long) : PackageWork
    data object WaitingForWifi : PackageWork
    data class Failed(val error: DownloadError) : PackageWork
}

data class OfflineState(
    val catalog: OfflineCatalog? = null,
    val installed: List<InstalledPackage> = emptyList(),
    /** By [RegionPackage.key]. */
    val work: Map<String, PackageWork> = emptyMap(),
    val usedBytes: Long = 0,
    val loading: Boolean = false,
    val catalogFailed: Boolean = false,
    /** Regions whose road files did not pass the last check; null while none has been made. */
    val damaged: Set<String>? = null,
    val checking: Boolean = false
) {
    fun installed(regionId: String, kind: PackageKind) = installed.firstOrNull { it.regionId == regionId && it.kind == kind }

    /** Installed packages the server has a newer version of. */
    val updates: List<RegionPackage>
        get() = installed.mapNotNull { have ->
            catalog?.regions?.firstOrNull { it.id == have.regionId }?.find(have.kind)?.takeIf { it.version != have.version }
        }

    val busy: Pair<String, PackageWork>?
        get() = work.entries.firstOrNull { it.value is PackageWork.Running || it.value is PackageWork.Installing }?.toPair()
}

/** The app side of offline regions: the catalog, one download at a time, and the engine over them. Main thread only. */
object OfflineRegions {
    private val scope = MainScope()
    private lateinit var app: Context
    private lateinit var store: RegionStore
    private lateinit var downloader: PackageDownloader
    private lateinit var catalogFile: File
    private var worker: Job? = null
    private val queue = LinkedHashMap<String, Pair<OfflineRegion, RegionPackage>>()

    /** The queue entry whose download should stop; read from the download thread. */
    @Volatile private var stopping: String? = null

    private val _state = MutableStateFlow(OfflineState())
    val state: StateFlow<OfflineState> = _state.asStateFlow()

    private val network = MutableStateFlow(Link())
    private data class Link(val online: Boolean = false, val wifi: Boolean = false)

    /** Null in a build without the engine. */
    var router: OfflineRoutingProvider? = null
        private set

    val online: Boolean get() = network.value.online

    fun install(context: Context) {
        app = context.applicationContext
        // Not in the backup: large, and free to download again.
        val root = File(app.noBackupFilesDir, "offline")
        store = RegionStore(root)
        catalogFile = File(root, "catalog.json")
        downloader = PackageDownloader(File(root, "downloads"), "AutoBridge/${BuildConfig.VERSION_NAME} (Android navigation)")
        if (!BuildConfig.OFFLINE_ROUTING) {
            ready = true
            return
        }
        router = OfflineEngineFactory.create(app, store, ::suspect)?.let { OfflineRoutingProvider(it) }
        watchNetwork()
        scope.launch {
            val saved = withContext(Dispatchers.IO) { readSavedCatalog() }
            withContext(Dispatchers.IO) { store.reload() }
            ready = true
            val broken = withContext(Dispatchers.IO) { store.incomplete() }
            _state.update { it.copy(catalog = saved, damaged = broken.ifEmpty { null }) }
            refreshInstalled()
        }
    }

    private fun watchNetwork() {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    this@OfflineRegions.network.value = Link(
                        online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    )
                }

                override fun onLost(network: Network) {
                    this@OfflineRegions.network.value = Link()
                }
            })
        }.onFailure { Log.w(TAG, "cannot watch the network", it) }
    }

    // ----- Questions -----

    fun coverage(point: GeoPoint): Coverage = store.coverageNow(point)

    /** Whether [mapFor] knows by now what is on the phone. */
    @Volatile var ready = false
        private set

    fun mapFor(point: GeoPoint): InstalledMap? = if (RouteSettings.current().offlineMap) store.mapFor(point) else null

    // ----- Catalog -----

    /** Its first line is the address it came from, so another server's list is never shown. */
    private fun readSavedCatalog(): OfflineCatalog? {
        val url = RouteSettings.current().catalogUrl
        val text = runCatching { catalogFile.readText() }.getOrNull() ?: return null
        return if (url.isNotEmpty() && text.substringBefore('\n') == url) OfflineCatalog.parse(text.substringAfter('\n'), url) else null
    }

    /** Asks the server what it offers. Only when the user opens the page or presses refresh. */
    fun refresh(http: HttpClient) {
        val url = RouteSettings.current().catalogUrl
        if (ValhallaRoutingProvider.hostOf(url) == null) {
            _state.update { it.copy(catalog = null, catalogFailed = false, loading = false) }
            return
        }
        _state.update { it.copy(loading = true, catalogFailed = false) }
        scope.launch {
            val found = try {
                val (status, body) = http.send(url, null)
                if (status == 200) OfflineCatalog.parse(body, url)?.also {
                    withContext(Dispatchers.IO) {
                        catalogFile.parentFile?.mkdirs()
                        catalogFile.writeText("$url\n$body")
                    }
                } else null
            } catch (error: IOException) {
                Log.i(TAG, "no catalog: ${error.message}")
                null
            }
            if (url != RouteSettings.current().catalogUrl) return@launch
            val kept = found ?: withContext(Dispatchers.IO) { readSavedCatalog() }
            _state.update { it.copy(catalog = kept, loading = false, catalogFailed = found == null) }
            markPartials(clean = found != null)
        }
    }

    /** Downloads left unfinished by an earlier run of the app show as paused. */
    private suspend fun markPartials(clean: Boolean) {
        val all = _state.value.catalog?.regions?.flatMap { it.packages }.orEmpty()
        val wanted = (all + queue.values.map { it.second }).map { downloader.partial(it) }.toSet()
        val parts = withContext(Dispatchers.IO) {
            // Parts of versions the server no longer offers can never be finished.
            if (clean) downloader.leftovers(wanted).forEach { it.delete() }
            all.associateWith { downloader.partial(it).length() }.filterValues { it > 0 }
        }
        _state.update { now ->
            now.copy(work = now.work + parts.filterKeys { it.key !in now.work }
                .map { (item, done) -> item.key to PackageWork.Paused(done, item.bytes) })
        }
    }

    private suspend fun refreshInstalled() {
        val (installed, used) = withContext(Dispatchers.IO) { store.installed() to store.usedBytes() }
        _state.update { it.copy(installed = installed, usedBytes = used) }
        OfflineNames.refresh(app, store::maps)
    }

    // ----- Downloads -----

    fun download(region: OfflineRegion, item: RegionPackage) {
        if (item.key in queue) return
        queue[item.key] = region to item
        report(item.key, PackageWork.Queued)
        // Allowed while a screen of the app is showing; the download runs without it otherwise.
        runCatching { app.startForegroundService(Intent(app, OfflineDownloadService::class.java)) }
            .onFailure { Log.w(TAG, "download service not started", it) }
        if (worker?.isActive != true) worker = scope.launch { drain() }
    }

    /**
     * Brings every outdated package up to date. All of them, because roads only join up between
     * regions of the same build.
     */
    fun updateAll() {
        val now = _state.value
        now.updates.forEach { item -> now.catalog?.regions?.firstOrNull { it.id == item.regionId }?.let { download(it, item) } }
    }

    fun pause(item: RegionPackage) {
        queue.remove(item.key)
        stopping = item.key
        report(item.key, PackageWork.Paused(downloader.partial(item).length(), item.bytes))
    }

    fun pauseAll() = queue.values.map { it.second }.forEach(::pause)

    /** Stops and forgets what was fetched. */
    fun cancel(item: RegionPackage) {
        queue.remove(item.key)
        stopping = item.key
        report(item.key, null)
        scope.launch {
            delay(CANCEL_SETTLE_MS)
            if (item.key !in queue) withContext(Dispatchers.IO) { downloader.partial(item).delete() }
        }
    }

    private suspend fun drain() {
        while (true) {
            val (region, item) = queue.values.firstOrNull() ?: break
            if (RouteSettings.current().wifiOnly && !network.value.wifi) {
                report(item.key, PackageWork.WaitingForWifi)
                combine(network, RouteSettings.config, _state) { net, config, _ -> net.wifi || !config.wifiOnly || item.key !in queue }.first { it }
                continue
            }
            val result = fetch(region, item)
            if (item.key !in queue) {
                // Paused or cancelled meanwhile. A last progress report may have come in after that.
                if (_state.value.work[item.key].let { it is PackageWork.Running || it is PackageWork.Installing }) pause(item)
                continue
            }
            if (result === WAIT) continue
            queue.remove(item.key)
            report(item.key, result)
            if (result == null) {
                _state.update { it.copy(damaged = it.damaged?.minus(item.regionId)) }
                refreshInstalled()
                // It may have brought the good copy of a tile its neighbours share.
                if (!_state.value.damaged.isNullOrEmpty()) check()
            }
        }
    }

    /** Null once installed, the failure otherwise, or [WAIT] when Wi-Fi went away. */
    private suspend fun fetch(region: OfflineRegion, item: RegionPackage): PackageWork? {
        var attempt = 0
        while (true) {
            stopping = null
            report(item.key, PackageWork.Running(downloader.partial(item).length(), item.bytes))
            try {
                withContext(Dispatchers.IO) {
                    val go = { stopping != item.key && (!RouteSettings.current().wifiOnly || network.value.wifi) }
                    var shownAt = 0L
                    val archive = downloader.fetch(item, go) { done ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - shownAt >= PROGRESS_EVERY_MS) {
                            shownAt = now
                            if (stopping != item.key) report(item.key, PackageWork.Running(done, item.bytes))
                        }
                    }
                    if (stopping == item.key) throw DownloadStopped()
                    report(item.key, PackageWork.Installing)
                    try {
                        store.install(item, region.bounds, archive) { stopping == item.key }
                    } catch (error: IOException) {
                        if (stopping == item.key) throw DownloadStopped()
                        Log.w(TAG, "cannot install ${item.key}", error)
                        throw DownloadException(DownloadError.INSTALL, error.message)
                    } finally {
                        // Paused in the middle: the file is whole and checked, so it is kept.
                        if (stopping != item.key) archive.delete()
                    }
                }
                Log.i(TAG, "installed ${item.key} ${item.version}")
                return null
            } catch (error: CancellationException) {
                throw error
            } catch (error: DownloadStopped) {
                return WAIT
            } catch (error: DownloadException) {
                Log.w(TAG, "${item.key}: ${error.error} ${error.message}")
                // A dropped connection is ordinary on a phone; the part is kept, so trying again is cheap.
                if (error.error != DownloadError.NETWORK || ++attempt > RETRIES || item.key !in queue) return PackageWork.Failed(error.error)
                delay(RETRY_AFTER_MS * attempt)
            }
        }
    }

    fun delete(regionId: String, kind: PackageKind) {
        scope.launch {
            withContext(Dispatchers.IO) { store.delete(regionId, kind) }
            _state.update { it.copy(damaged = it.damaged?.minus(regionId)) }
            refreshInstalled()
        }
    }

    /** Reads every road file and compares it with what was installed. */
    fun check() {
        if (_state.value.checking) return
        _state.update { it.copy(checking = true) }
        scope.launch {
            val found = withContext(Dispatchers.IO) { store.damaged().also { store.reload() } }
            _state.update { it.copy(damaged = found, checking = false) }
        }
    }

    /** The engine could not read the tiles: find out which region, so the page can say so. Any thread. */
    private fun suspect() {
        scope.launch {
            val now = SystemClock.elapsedRealtime()
            if (!_state.value.damaged.isNullOrEmpty() || now - suspectedAt < CHECK_AGAIN_MS) return@launch
            suspectedAt = now
            check()
        }
    }

    private var suspectedAt = -CHECK_AGAIN_MS

    private fun report(key: String, work: PackageWork?) =
        _state.update { it.copy(work = if (work == null) it.work - key else it.work + (key to work)) }

    private val WAIT = PackageWork.Queued
    private const val TAG = "AutoBridgeOffline"
    private const val CHECK_AGAIN_MS = 10 * 60_000L
    private const val RETRIES = 4
    private const val RETRY_AFTER_MS = 3_000L
    private const val PROGRESS_EVERY_MS = 500L
    private const val CANCEL_SETTLE_MS = 1_500L
}
