package dev.autobridge.projection.cluster

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.duoscreen.DuoScreenController
import dev.autobridge.duoscreen.layout.DuoScreenStore
import dev.autobridge.duoscreen.source.DuoPaneSources
import dev.autobridge.duoscreen.system.DuoScreenOps
import dev.autobridge.logging.StructuredLog
import dev.autobridge.settings.ScreenAppearance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Two screens at once on this phone: a Duo Screen session on the activity's own surface, with a
 * projected picture in at least one pane. Layouts, the draggable seam, swapping and the controls
 * are Duo Screen's; this activity supplies the surface, the gestures and the panes' sources.
 */
class DualDisplayActivity : ClusterActivity() {
    companion object {
        private const val EXTRA_MODE = "mode"
        private const val TAG = "AutoBridgeCluster"
        internal fun intent(context: Context, mode: ClusterDisplayMode, app: String? = null) =
            Intent(context, DualDisplayActivity::class.java).putExtra(EXTRA_MODE, mode.name).putExtra(EXTRA_APP, app)

        private const val EXTRA_APP = "app"
    }

    private lateinit var duo: PhoneDisplayContext
    internal lateinit var controller: DuoScreenController
        private set
    private lateinit var surfaceView: SurfaceView
    private var scope: CoroutineScope? = null
    private var running = false
    private var portrait = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        duo = PhoneDisplayContext(this)
        ClusterPanes.register(this)
        if (savedInstanceState == null) {
            val mode = ClusterDisplayMode.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_MODE) }
                ?: ClusterDisplayMode.MAP_DASHBOARD
            DuoScreenStore.setPaneCount(duo, 2)
            DuoScreenStore.setPackage(duo, 0, mode.first)
            DuoScreenStore.setPackage(duo, 1, mode.second ?: intent.getStringExtra(EXTRA_APP))
        }
        portrait = isPortrait(resources.configuration)
        DuoScreenStore.setPreset(duo, ClusterDisplayMode.turned(DuoScreenStore.preset(duo), portrait))
        controller = DuoScreenController(duo, place = DuoScreenController.Place.PHONE)
        // The real context: the backend is the driver's one choice for the whole app, not this layout's.
        DuoScreenOps.prepare(applicationContext) {
            if (!isDestroyed) {
                controller.onBackendReady()
                fallBack(ClusterLink.state.value)
            }
        }
        controller.chromeListener = object : DuoScreenController.ChromeListener {
            override fun onChangeAppRequested(paneId: Int) = pickPane(paneId)
            override fun onKeyboardRequested(paneId: Int) =
                Toast.makeText(this@DualDisplayActivity, R.string.cluster_no_keyboard, Toast.LENGTH_SHORT).show()
        }
        surfaceView = SurfaceView(this)
        surfaceView.contentDescription = getString(R.string.cluster_dual_title)
        setContentView(surfaceView)
        setBarsHidden(true)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit

            // Also after a rotation or a window resize: the session goes on at the new size.
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                running = controller.start(holder.surface, width, height, resources.displayMetrics.densityDpi, emptyList())
                StructuredLog.i(TAG, "Dual display ${width}x$height running=$running")
                val upright = height > width
                if (upright != portrait) {
                    portrait = upright
                    controller.applyPreset(ClusterDisplayMode.turned(DuoScreenStore.preset(duo), upright))
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                running = false
                controller.detach()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        scope = MainScope().also { it.launch { ClusterLink.state.collect(::fallBack) } }
    }

    override fun onStop() {
        scope?.cancel()
        scope = null
        super.onStop()
    }

    override fun onDestroy() {
        if (::controller.isInitialized) controller.stop()
        super.onDestroy()
    }

    private fun isPortrait(config: Configuration) = config.screenHeightDp > config.screenWidthDp

    /**
     * When the projected map is not going to come and Duo Screen can run apps, the Maps app takes
     * the map's pane at once - what Duo Screen did before this existed. Otherwise the pane keeps
     * its note, which says what is missing.
     */
    private fun fallBack(state: ClusterState) {
        if (!state.unsupported || !DuoScreenOps.isAvailable) return
        val pane = DuoScreenStore.packages(duo).indexOf(ClusterPanes.MAP)
        if (pane < 0 || packageManager.getLaunchIntentForPackage(MAPS_PACKAGE) == null) return
        DuoScreenStore.setPackage(duo, pane, MAPS_PACKAGE)
        controller.applyStoredSettings()
        Toast.makeText(this, R.string.cluster_fell_back, Toast.LENGTH_LONG).show()
    }

    private fun pickPane(paneId: Int) {
        val sources = ClusterPanes.labels.map { (id, label) -> id to getString(label) }
        val apps = if (DuoScreenOps.isAvailable) launchableApps(this) else emptyList()
        val choices = sources + apps
        AlertDialog.Builder(this, ScreenAppearance.dialogTheme())
            .setTitle(R.string.cluster_pick_pane)
            .setItems(choices.map { it.second }.toTypedArray()) { _, index -> setPane(paneId, choices[index].first) }
            .show()
    }

    /** A source has one surface, so choosing what the other pane shows swaps the two. */
    private fun setPane(paneId: Int, id: String) {
        val now = DuoScreenStore.packages(duo)
        val other = now.indexOf(id).takeIf { it >= 0 && it != paneId && DuoPaneSources.isSource(id) }
        if (other != null) DuoScreenStore.setPackage(duo, other, now.getOrNull(paneId))
        DuoScreenStore.setPackage(duo, paneId, id)
        controller.applyStoredSettings()
    }

    // --- the gestures a car host would report ---

    private val gestures by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true

            override fun onSingleTapUp(event: MotionEvent): Boolean {
                controller.onClick(event.x.toInt(), event.y.toInt())
                return true
            }

            override fun onScroll(down: MotionEvent?, event: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                controller.onScroll(distanceX.toInt(), distanceY.toInt())
                return true
            }

            override fun onFling(down: MotionEvent?, event: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                controller.onFling(velocityX.toInt(), velocityY.toInt())
                return true
            }
        }).apply { setIsLongpressEnabled(false) }
    }

    private val pinches by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                controller.onScale(detector.focusX.toInt(), detector.focusY.toInt(), detector.scaleFactor)
                return true
            }
        })
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!running) return super.onTouchEvent(event)
        pinches.onTouchEvent(event)
        if (!pinches.isInProgress) gestures.onTouchEvent(event)
        return true
    }
}

/** Launchable apps as package and name, by name. */
internal fun launchableApps(context: Context): List<Pair<String, String>> {
    val pm = context.packageManager
    return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
        .distinctBy { it.first }
        .sortedBy { it.second.lowercase() }
}
